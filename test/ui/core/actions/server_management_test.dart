import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_dotenv/flutter_dotenv.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pi_hole_client/domain/model/server/server.dart';
import 'package:pi_hole_client/ui/core/actions/server_management.dart';
import 'package:pi_hole_client/ui/core/view_models/servers_viewmodel.dart';
import 'package:pi_hole_client/utils/access_timer.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';
import 'package:pi_hole_client/utils/widget_channel.dart';

import '../../../../testing/fakes/repositories/local/fake_server_repository.dart';
import '../../../../testing/test_app.dart';

/// Disable and enable buttons with devices chosen in Disable timers.
void main() async {
  TestWidgetsFlutterBinding.ensureInitialized();
  await dotenv.load();

  const channel = MethodChannel('pihole/widget');
  const server = Server(
    address: 'http://localhost:8081',
    alias: 'test v6',
    defaultServer: false,
    apiVersion: 'v6',
    allowUntrustedCert: false,
    ignoreCertificateErrors: false,
  );

  late List<MethodCall> calls;
  late Map<String, Object? Function(MethodCall)> answers;
  late ServersViewModel serversViewModel;
  var bypassActive = false;

  setUp(() {
    calls = [];
    bypassActive = false;
    answers = {
      'getAccessTimer': (_) => {
        'disableHours': 1,
        'cooldownHours': 0,
        'cooldownRemainingMs': 0,
        'disablePresetsMinutes': [10, 20, 40, 60],
      },
      'getBypassDevices': (_) => [
        {'id': 'aa:bb', 'label': 'Phone'},
      ],
      'getDeviceBypass': (_) => {'active': bypassActive, 'expiresAtMs': 0},
      'disableDevices': (_) {
        bypassActive = true;
        return 'ok';
      },
      'restoreDevices': (_) {
        bypassActive = false;
        return 'ok';
      },
    };
    AccessTimer.debugIsSupportedOverride = true;
    DeviceBypass.debugIsSupportedOverride = true;
    WidgetChannel.debugIsSupportedOverride = true;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          return answers[call.method]?.call(call);
        });
    serversViewModel = ServersViewModel(FakeServerRepository())
      ..setselectedServer(server: server);
  });

  tearDown(() {
    AccessTimer.debugIsSupportedOverride = null;
    DeviceBypass.debugIsSupportedOverride = null;
    WidgetChannel.debugIsSupportedOverride = null;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  Future<void> pumpButton(
    WidgetTester tester,
    Future<void> Function(BuildContext) action,
  ) async {
    await tester.pumpWidget(
      buildTestApp(
        Builder(
          builder: (context) => TextButton(
            onPressed: () => action(context),
            child: const Text('go'),
          ),
        ),
        serversViewModel: serversViewModel,
        repositoryBundle: createFakeRepositoryBundle(),
      ),
    );
    await tester.tap(find.text('go'));
    await tester.pumpAndSettle();
  }

  List<String> methods() => calls.map((c) => c.method).toList();

  testWidgets('disable takes only the chosen devices off blocking', (
    tester,
  ) async {
    serversViewModel.updateselectedServerStatus(true);

    await pumpButton(tester, (context) => disableServer(600, context));

    final disable = calls.singleWhere((c) => c.method == 'disableDevices');
    expect(disable.arguments, {'serverId': server.address, 'seconds': 600});
    expect(methods(), contains('recordAccessTimerDisable'));
    expect(serversViewModel.deviceBypassActive, isTrue);
    expect(serversViewModel.selectedServerEnabled, isFalse);
    expect(find.text('Pi-hole disabled for 1 device'), findsOneWidget);
  });

  testWidgets('a failed device disable says why', (tester) async {
    answers['disableDevices'] = (_) => 'unreachable';

    await pumpButton(tester, (context) => disableServer(600, context));

    expect(methods(), isNot(contains('recordAccessTimerDisable')));
    expect(serversViewModel.deviceBypassActive, isFalse);
    expect(
      find.text('Pi-hole is unreachable. Check your connection.'),
      findsOneWidget,
    );
  });

  testWidgets('an expired session is reported', (tester) async {
    answers['disableDevices'] = (_) => 'auth';

    await pumpButton(tester, (context) => disableServer(600, context));

    expect(
      find.text(
        'The session has expired. Reconnect to the server and try again.',
      ),
      findsOneWidget,
    );
  });

  testWidgets('with no devices chosen Pi-hole is disabled for everyone', (
    tester,
  ) async {
    answers['getBypassDevices'] = (_) => <Object>[];

    await pumpButton(tester, (context) => disableServer(600, context));

    expect(methods(), isNot(contains('disableDevices')));
    expect(serversViewModel.selectedServerBlockingEnabled, isFalse);
  });

  testWidgets('enable puts the devices back', (tester) async {
    bypassActive = true;
    serversViewModel
      ..updateselectedServerStatus(true)
      ..setDeviceBypassActive(true);

    await pumpButton(tester, enableServer);

    expect(methods(), contains('restoreDevices'));
    expect(serversViewModel.deviceBypassActive, isFalse);
    expect(serversViewModel.selectedServerEnabled, isTrue);
  });

  testWidgets('enable also turns on a Pi-hole that is off', (tester) async {
    bypassActive = true;
    serversViewModel
      ..updateselectedServerStatus(false)
      ..setDeviceBypassActive(true);

    await pumpButton(tester, enableServer);

    expect(methods(), contains('restoreDevices'));
    expect(serversViewModel.selectedServerBlockingEnabled, isTrue);
  });

  testWidgets('a failed restore keeps the devices off', (tester) async {
    answers['restoreDevices'] = (_) => 'failed';
    bypassActive = true;
    serversViewModel
      ..updateselectedServerStatus(true)
      ..setDeviceBypassActive(true);

    await pumpButton(tester, enableServer);

    expect(serversViewModel.deviceBypassActive, isTrue);
    expect(find.text("Couldn't enable server."), findsOneWidget);
  });
}
