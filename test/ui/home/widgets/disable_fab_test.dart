import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_dotenv/flutter_dotenv.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pi_hole_client/domain/model/dns/dns.dart';
import 'package:pi_hole_client/domain/model/enums.dart';
import 'package:pi_hole_client/domain/model/server/server.dart';
import 'package:pi_hole_client/ui/core/view_models/servers_viewmodel.dart';
import 'package:pi_hole_client/ui/home/widgets/disable_fab.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';
import 'package:result_dart/result_dart.dart';

import '../../../../testing/fakes/repositories/api/fake_dns_repository.dart';
import '../../../../testing/fakes/repositories/local/fake_server_repository.dart';
import '../../../../testing/test_app.dart';

class _TimerDnsRepository extends FakeDnsRepository {
  _TimerDnsRepository(this.timer);

  final int? timer;

  @override
  Future<Result<Blocking>> fetchBlockingStatus({
    bool skipRenewal = false,
  }) async => Success(Blocking(status: DnsBlockingStatus.disabled, timer: timer));
}

void main() async {
  TestWidgetsFlutterBinding.ensureInitialized();
  await dotenv.load();

  group('formatCountdown', () {
    test('minutes and seconds under one hour', () {
      expect(formatCountdown(const Duration(minutes: 42, seconds: 15)), '42:15');
      expect(formatCountdown(const Duration(seconds: 5)), '00:05');
      // Rounded up: a countdown just started shows the full time.
      expect(formatCountdown(const Duration(milliseconds: 2534100)), '42:15');
    });

    test('hours from one hour up', () {
      expect(formatCountdown(const Duration(hours: 1, minutes: 5, seconds: 12)), '1:05:12');
      expect(formatCountdown(const Duration(hours: 12)), '12:00:00');
    });

    test('never below zero', () {
      expect(formatCountdown(const Duration(seconds: -3)), '00:00');
    });
  });

  group('DisableFab', () {
    const channel = MethodChannel('pihole/widget');
    const server = Server(
      address: 'http://localhost:8081',
      alias: 'test',
      defaultServer: false,
      apiVersion: 'v6',
      allowUntrustedCert: false,
      ignoreCertificateErrors: false,
    );
    late Map<String, Object?> bypass;
    var taps = 0;

    setUp(() {
      taps = 0;
      bypass = {'active': false, 'expiresAtMs': 0};
      DeviceBypass.debugIsSupportedOverride = true;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            return call.method == 'getDeviceBypass' ? bypass : null;
          });
    });

    tearDown(() {
      DeviceBypass.debugIsSupportedOverride = null;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, null);
    });

    Future<ServersViewModel> pump(
      WidgetTester tester, {
      required bool enabled,
      int? timer,
      bool devices = false,
    }) async {
      final servers = ServersViewModel(FakeServerRepository())
        ..setselectedServer(server: server)
        ..updateselectedServerStatus(enabled);
      await tester.pumpWidget(
        buildTestApp(
          DisableFab(onPressed: () => taps++),
          serversViewModel: servers,
          repositoryBundle: createFakeRepositoryBundle(
            dns: _TimerDnsRepository(timer),
          ),
        ),
      );
      await tester.pump();
      if (devices) servers.setDeviceBypassActive(true);
      await tester.pump();
      await tester.pump();
      return servers;
    }

    testWidgets('enabled: the usual round shield button', (tester) async {
      await pump(tester, enabled: true);

      expect(find.byIcon(Icons.shield_rounded), findsOneWidget);
      expect(find.byKey(const Key('disableFabCountdown')), findsNothing);
      await tester.tap(find.byType(FloatingActionButton));
      expect(taps, 1);
    });

    testWidgets('disabled for a while: shows the time left', (
      tester,
    ) async {
      await pump(tester, enabled: false, timer: 2535);

      expect(find.text('42:15'), findsOneWidget);

      await tester.tap(find.byKey(const Key('disableFabCountdown')));
      expect(taps, 1);
    });

    testWidgets('disabled with no end: shows infinity', (tester) async {
      await pump(tester, enabled: false);

      expect(find.text('∞'), findsOneWidget);
    });

    testWidgets('devices off: uses the devices end time', (tester) async {
      bypass = {
        'active': true,
        'expiresAtMs':
            DateTime.now().millisecondsSinceEpoch + 3725 * 1000 - 100,
      };
      await pump(tester, enabled: true, devices: true);

      expect(find.text('1:02:05'), findsOneWidget);
    });

    testWidgets('back on: the countdown goes away', (tester) async {
      final servers = await pump(tester, enabled: false);
      expect(find.text('∞'), findsOneWidget);

      servers.updateselectedServerStatus(true);
      await tester.pump();

      expect(find.text('∞'), findsNothing);
      expect(find.byIcon(Icons.shield_rounded), findsOneWidget);
    });
  });
}
