import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_dotenv/flutter_dotenv.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pi_hole_client/domain/model/ftl/client.dart';
import 'package:pi_hole_client/domain/model/network/network.dart';
import 'package:pi_hole_client/ui/core/view_models/app_config_viewmodel.dart';
import 'package:pi_hole_client/ui/settings/app_settings/widgets/device_picker_screen.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';
import 'package:result_dart/result_dart.dart';

import '../../../../testing/fakes/repositories/api/fake_ftl_repository.dart';
import '../../../../testing/fakes/repositories/api/fake_network_repository.dart';
import '../../../../testing/fakes/repositories/local/fake_app_config_repository.dart';
import '../../../../testing/test_app.dart';

class _PhoneFtlRepository extends FakeFtlRepository {
  @override
  Future<Result<FtlClient>> fetchInfoClient() async =>
      const Success(FtlClient(addr: '192.168.1.52'));
}

Device _device({
  required String hwaddr,
  required List<String> ips,
  String? name,
  String? vendor,
  int lastQuery = 0,
}) => Device(
  id: hwaddr.hashCode,
  hwaddr: hwaddr,
  interface: 'eth0',
  firstSeen: DateTime.fromMillisecondsSinceEpoch(0),
  lastQuery: DateTime.fromMillisecondsSinceEpoch(lastQuery),
  numQueries: 1,
  macVendor: vendor,
  ips: [
    for (final ip in ips)
      DeviceIp(
        ip: ip,
        name: name,
        lastSeen: DateTime.fromMillisecondsSinceEpoch(0),
        nameUpdated: DateTime.fromMillisecondsSinceEpoch(0),
      ),
  ],
);

void main() async {
  TestWidgetsFlutterBinding.ensureInitialized();
  await dotenv.load();

  group('buildRows', () {
    test('puts this phone first, then the most recent devices', () {
      final rows = buildRows(
        [
          _device(
            hwaddr: 'AA:00:00:00:00:01',
            ips: ['10.0.0.1'],
            name: 'tv',
            lastQuery: 1,
          ),
          _device(
            hwaddr: 'AA:00:00:00:00:02',
            ips: ['10.0.0.2'],
            name: 'laptop',
            lastQuery: 3,
          ),
          _device(
            hwaddr: 'AA:00:00:00:00:03',
            ips: ['10.0.0.3', 'fe80::3'],
            name: 'pixel',
            lastQuery: 2,
          ),
        ],
        thisPhoneAddress: 'fe80::3',
        thisPhoneLabel: 'This phone',
      );

      expect(rows.map((r) => r.device.label), [
        'This phone (pixel)',
        'laptop',
        'tv',
      ]);
      expect(rows.first.isThisPhone, isTrue);
      expect(rows.first.device.id, 'aa:00:00:00:00:03');
      expect(rows.first.details, 'AA:00:00:00:00:03 · 10.0.0.3 · fe80::3');
    });

    test('uses the IP for devices without a MAC, and skips duplicates', () {
      final rows = buildRows(
        [
          _device(hwaddr: 'ip-10.6.0.2', ips: ['10.6.0.2'], lastQuery: 2),
          _device(hwaddr: 'ip-10.6.0.2', ips: ['10.6.0.2'], lastQuery: 1),
          _device(
            hwaddr: 'BB:00:00:00:00:01',
            ips: [],
            vendor: 'Acme',
            lastQuery: 0,
          ),
          _device(
            hwaddr: 'BB:00:00:00:00:02',
            ips: [],
            vendor: '',
            lastQuery: 0,
          ),
        ],
        thisPhoneAddress: null,
        thisPhoneLabel: 'This phone',
      );

      expect(rows.map((r) => r.device.id), [
        '10.6.0.2',
        'bb:00:00:00:00:01',
        'bb:00:00:00:00:02',
      ]);
      expect(rows.first.details, '10.6.0.2');
      expect(rows[1].device.label, 'Acme');
      expect(rows[2].device.label, 'bb:00:00:00:00:02');
    });
  });

  group('DevicePickerScreen', () {
    const channel = MethodChannel('pihole/widget');
    late List<MethodCall> calls;
    late List<Map<String, String>> saved;

    setUp(() {
      calls = [];
      saved = [];
      DeviceBypass.debugIsSupportedOverride = true;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            calls.add(call);
            if (call.method == 'getBypassDevices') return saved;
            return null;
          });
    });

    tearDown(() {
      DeviceBypass.debugIsSupportedOverride = null;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, null);
    });

    Future<AppConfigViewModel> pump(
      WidgetTester tester, {
      FakeNetworkRepository? network,
    }) async {
      tester.view.physicalSize = const Size(1080, 2400);
      tester.view.devicePixelRatio = 2.625;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      final appConfig = AppConfigViewModel(FakeAppConfigRepository());
      await tester.pumpWidget(
        buildTestApp(
          const DevicePickerScreen(serverAddress: 'http://localhost:8081'),
          appConfigViewModel: appConfig,
          repositoryBundle: createFakeRepositoryBundle(
            ftl: _PhoneFtlRepository(),
            network: network,
          ),
        ),
      );
      await tester.pumpAndSettle();
      return appConfig;
    }

    testWidgets(
      'lists the devices with this phone first and saves the choice',
      (tester) async {
        await pump(tester);

        expect(find.text('This phone (ubuntu-server)'), findsOneWidget);
        final labels = tester
            .widgetList<CheckboxListTile>(find.byType(CheckboxListTile))
            .map((t) => (t.title! as Text).data)
            .toList();
        expect(labels.first, 'This phone (ubuntu-server)');

        await tester.tap(
          find.byKey(const ValueKey('device-00:11:22:33:44:xx')),
        );
        await tester.pump();
        await tester.tap(find.text('Save'));
        await tester.pumpAndSettle();

        final set = calls.lastWhere((c) => c.method == 'setBypassDevices');
        expect(set.arguments, {
          'serverId': 'http://localhost:8081',
          'devices': [
            {'id': '00:11:22:33:44:xx', 'label': 'This phone (ubuntu-server)'},
          ],
        });
        // Saved: back to Disable timers.
        expect(find.byType(DevicePickerScreen), findsNothing);
      },
    );

    testWidgets('unticking a saved device removes it', (tester) async {
      saved = [
        {'id': '00:11:22:33:44:55', 'label': 'ubuntu-server'},
      ];
      await pump(tester);

      final tile = find.byKey(const ValueKey('device-00:11:22:33:44:55'));
      expect(tester.widget<CheckboxListTile>(tile).value, isTrue);
      await tester.tap(tile);
      await tester.pump();
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();

      final set = calls.lastWhere((c) => c.method == 'setBypassDevices');
      expect((set.arguments as Map)['devices'], isEmpty);
    });

    testWidgets('keeps saved devices when Pi-hole cannot list them', (
      tester,
    ) async {
      saved = [
        {'id': 'aa:bb:cc:dd:ee:ff', 'label': 'Old phone'},
      ];
      await pump(tester, network: FakeNetworkRepository()..shouldFail = true);

      expect(
        find.text("Couldn't load the devices from Pi-hole."),
        findsOneWidget,
      );
      expect(find.text('Old phone'), findsOneWidget);
    });

    testWidgets('shows saved devices Pi-hole no longer lists', (tester) async {
      saved = [
        {'id': '10.6.0.9', 'label': 'VPN phone'},
      ];
      await pump(tester);

      expect(find.text('VPN phone'), findsOneWidget);
    });

    testWidgets('says so when Pi-hole has seen no device', (tester) async {
      await pump(tester, network: FakeNetworkRepository()..devices = []);

      expect(find.text("Pi-hole hasn't seen any device yet."), findsOneWidget);
    });

    testWidgets('reports a failed save', (tester) async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'setBypassDevices') {
              throw PlatformException(code: 'x');
            }
            return call.method == 'getBypassDevices' ? saved : null;
          });
      await pump(tester);

      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();

      expect(find.text('Devices could not be saved'), findsOneWidget);
    });
  });
}
