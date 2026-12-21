import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_dotenv/flutter_dotenv.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pi_hole_client/domain/model/server/server.dart';
import 'package:pi_hole_client/ui/core/view_models/servers_viewmodel.dart';
import 'package:pi_hole_client/ui/settings/app_settings/widgets/access_timer_screen.dart';
import 'package:pi_hole_client/ui/settings/app_settings/widgets/device_picker_screen.dart';
import 'package:pi_hole_client/utils/access_timer.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';

import '../../../../testing/fakes/repositories/local/fake_server_repository.dart';
import '../../../../testing/test_app.dart';

/// Disable timers > Devices.
void main() async {
  TestWidgetsFlutterBinding.ensureInitialized();
  await dotenv.load();

  const channel = MethodChannel('pihole/widget');
  late List<Map<String, String>> saved;

  Server server(String apiVersion) => Server(
    address: 'http://localhost:8081',
    alias: 'test',
    defaultServer: false,
    apiVersion: apiVersion,
    allowUntrustedCert: false,
    ignoreCertificateErrors: false,
  );

  setUp(() {
    saved = [];
    AccessTimer.debugIsSupportedOverride = true;
    DeviceBypass.debugIsSupportedOverride = true;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          switch (call.method) {
            case 'getAccessTimer':
              return {
                'disableHours': 1,
                'cooldownHours': 4,
                'cooldownRemainingMs': 0,
                'disablePresetsMinutes': [10, 20, 40, 60],
              };
            case 'getBypassDevices':
              return saved;
            case 'setBypassDevices':
              saved = [
                for (final d in (call.arguments as Map)['devices'] as List)
                  Map<String, String>.from(d as Map),
              ];
              return null;
          }
          return null;
        });
  });

  tearDown(() {
    AccessTimer.debugIsSupportedOverride = null;
    DeviceBypass.debugIsSupportedOverride = null;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  Future<void> pump(WidgetTester tester, Server? selected) async {
    tester.view.physicalSize = const Size(1080, 4000);
    tester.view.devicePixelRatio = 2.625;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    final servers = ServersViewModel(FakeServerRepository())
      ..setselectedServer(server: selected);
    await tester.pumpWidget(
      buildTestApp(
        const AccessTimerScreen(),
        serversViewModel: servers,
        repositoryBundle: createFakeRepositoryBundle(),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('with no devices chosen it says all devices', (tester) async {
    await pump(tester, server('v6'));

    expect(find.text('Devices'), findsOneWidget);
    expect(find.text('All devices'), findsOneWidget);
  });

  testWidgets('shows the chosen devices and lets you change them', (
    tester,
  ) async {
    saved = [
      {'id': 'aa:bb', 'label': 'Phone'},
    ];
    await pump(tester, server('v6'));

    expect(find.text('Phone'), findsOneWidget);

    await tester.tap(find.byKey(const Key('disableTimersDevices')));
    await tester.pumpAndSettle();
    expect(find.byType(DevicePickerScreen), findsOneWidget);

    await tester.tap(find.byKey(const ValueKey('device-00:11:22:33:44:55')));
    await tester.pump();
    await tester.tap(find.text('Save').last);
    await tester.pumpAndSettle();

    expect(find.byType(DevicePickerScreen), findsNothing);
    expect(saved.map((d) => d['id']), ['00:11:22:33:44:55', 'aa:bb']);
  });

  testWidgets('needs a Pi-hole v6 server', (tester) async {
    await pump(tester, server('v5'));

    expect(find.text('Connect to a Pi-hole v6 server first.'), findsOneWidget);
    await tester.tap(find.byKey(const Key('disableTimersDevices')));
    await tester.pumpAndSettle();
    expect(find.byType(DevicePickerScreen), findsNothing);
  });
}
