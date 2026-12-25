import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const channel = MethodChannel('pihole/widget');
  final calls = <MethodCall>[];
  Object? Function(MethodCall call) answer = (_) => null;

  setUp(() {
    calls.clear();
    DeviceBypass.debugIsSupportedOverride = true;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          return answer(call);
        });
  });

  tearDown(() {
    DeviceBypass.debugIsSupportedOverride = null;
    answer = (_) => null;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  test('getDevices reads id and label, skipping bad items', () async {
    answer = (_) => [
      {'id': 'aa:bb', 'label': 'Phone'},
      {'id': '10.0.0.2'},
      {'label': 'no id'},
    ];

    final devices = await DeviceBypass.getDevices('http://pi');

    expect(calls.single.method, 'getBypassDevices');
    expect(calls.single.arguments, {'serverId': 'http://pi'});
    expect(devices.map((d) => d.id), ['aa:bb', '10.0.0.2']);
    expect(devices.map((d) => d.label), ['Phone', '10.0.0.2']);
  });

  test('getDevices returns nothing when the call fails', () async {
    answer = (_) => throw PlatformException(code: 'x');

    expect(await DeviceBypass.getDevices('http://pi'), isEmpty);
  });

  test('setDevices sends id and label', () async {
    final ok = await DeviceBypass.setDevices('http://pi', const [
      BypassDevice(id: 'aa:bb', label: 'Phone'),
    ]);

    expect(ok, isTrue);
    expect(calls.single.method, 'setBypassDevices');
    expect(calls.single.arguments, {
      'serverId': 'http://pi',
      'devices': [
        {'id': 'aa:bb', 'label': 'Phone'},
      ],
    });
  });

  test('setDevices reports a failure', () async {
    answer = (_) => throw PlatformException(code: 'x');

    expect(await DeviceBypass.setDevices('http://pi', const []), isFalse);
  });

  test('isActive reads the running state', () async {
    answer = (_) => {'active': true, 'expiresAtMs': 0};
    expect(await DeviceBypass.isActive('http://pi'), isTrue);

    answer = (_) => {'active': false, 'expiresAtMs': 0};
    expect(await DeviceBypass.isActive('http://pi'), isFalse);

    answer = (_) => throw PlatformException(code: 'x');
    expect(await DeviceBypass.isActive('http://pi'), isFalse);
  });

  test('expiresAt gives the end time, 0 for no end, null when not running', () async {
    answer = (_) => {'active': true, 'expiresAtMs': 1234};
    expect(await DeviceBypass.expiresAt('http://pi'), 1234);

    answer = (_) => {'active': true};
    expect(await DeviceBypass.expiresAt('http://pi'), 0);

    answer = (_) => {'active': false, 'expiresAtMs': 1234};
    expect(await DeviceBypass.expiresAt('http://pi'), isNull);
  });

  test('disable and restore map the answer to a result', () async {
    answer = (_) => 'ok';
    expect(
      await DeviceBypass.disable('http://pi', 3600),
      DeviceBypassResult.ok,
    );
    expect(calls.last.method, 'disableDevices');
    expect(calls.last.arguments, {'serverId': 'http://pi', 'seconds': 3600});

    answer = (_) => 'unreachable';
    expect(
      await DeviceBypass.restore('http://pi'),
      DeviceBypassResult.unreachable,
    );
    expect(calls.last.method, 'restoreDevices');

    answer = (_) => 'auth';
    expect(await DeviceBypass.restore('http://pi'), DeviceBypassResult.auth);

    answer = (_) => 'something else';
    expect(await DeviceBypass.restore('http://pi'), DeviceBypassResult.failed);

    answer = (_) => throw PlatformException(code: 'x');
    expect(await DeviceBypass.restore('http://pi'), DeviceBypassResult.failed);
  });

  test('without Android support nothing is called', () async {
    DeviceBypass.debugIsSupportedOverride = false;

    expect(await DeviceBypass.getDevices('http://pi'), isEmpty);
    expect(await DeviceBypass.setDevices('http://pi', const []), isFalse);
    expect(await DeviceBypass.isActive('http://pi'), isFalse);
    expect(
      await DeviceBypass.disable('http://pi', 60),
      DeviceBypassResult.failed,
    );
    expect(calls, isEmpty);
  });

  test('clientIdFor prefers the MAC address', () {
    expect(
      DeviceBypass.clientIdFor('AA:BB:CC:00:11:22', ['10.0.0.2']),
      'aa:bb:cc:00:11:22',
    );
    expect(DeviceBypass.clientIdFor('ip-10.6.0.2', ['10.6.0.2']), '10.6.0.2');
    expect(
      DeviceBypass.clientIdFor('00:00:00:00:00:00', ['10.0.0.3']),
      '10.0.0.3',
    );
    expect(DeviceBypass.clientIdFor('', const []), '');
  });

  test('devices are equal by id', () {
    expect(
      const BypassDevice(id: 'a', label: 'x'),
      const BypassDevice(id: 'a', label: 'y'),
    );
    expect(const BypassDevice(id: 'a', label: 'x').hashCode, 'a'.hashCode);
  });
}
