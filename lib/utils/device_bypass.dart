import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:pi_hole_client/utils/logger.dart';

/// A device chosen in Disable timers. [id] is the Pi-hole client (a MAC
/// address, or an IP for devices Pi-hole only knows by IP, e.g. over a VPN).
@immutable
class BypassDevice {
  const BypassDevice({required this.id, required this.label});

  final String id;
  final String label;

  @override
  bool operator ==(Object other) => other is BypassDevice && other.id == id;

  @override
  int get hashCode => id.hashCode;
}

/// Outcome of taking the devices off blocking or putting them back.
enum DeviceBypassResult { ok, auth, unreachable, failed }

/// "Disable only for some devices".
///
/// When devices are chosen in Disable timers, the widget and the app's
/// disable button take only those devices off blocking (Pi-hole stays on for
/// everyone else), by moving them to a Pi-hole group without block lists.
/// The phone puts them back when the time is up.
///
/// The work is done on the Android side (shared with the widgets) through
/// the `pihole/widget` MethodChannel. Other platforms always disable Pi-hole
/// for everyone.
class DeviceBypass {
  static const MethodChannel _channel = MethodChannel('pihole/widget');

  /// Test-only switch for [isSupported]. Never set outside tests.
  @visibleForTesting
  static bool? debugIsSupportedOverride;

  static bool get isSupported =>
      debugIsSupportedOverride ?? (!kIsWeb && Platform.isAndroid);

  static Future<List<BypassDevice>> getDevices(String serverAddress) async {
    if (!isSupported) return const [];
    try {
      final raw = await _channel.invokeListMethod<Object?>('getBypassDevices', {
        'serverId': serverAddress,
      });
      return [
        for (final item in raw ?? const <Object?>[])
          if (item is Map && item['id'] is String)
            BypassDevice(
              id: item['id'] as String,
              label: item['label'] as String? ?? item['id'] as String,
            ),
      ];
    } catch (e) {
      logger.w('DeviceBypass getDevices failed: $e');
      return const [];
    }
  }

  static Future<bool> setDevices(
    String serverAddress,
    List<BypassDevice> devices,
  ) async {
    if (!isSupported) return false;
    try {
      await _channel.invokeMethod('setBypassDevices', {
        'serverId': serverAddress,
        'devices': [
          for (final d in devices) {'id': d.id, 'label': d.label},
        ],
      });
      return true;
    } catch (e) {
      logger.w('DeviceBypass setDevices failed: $e');
      return false;
    }
  }

  /// Whether some devices are off blocking right now.
  static Future<bool> isActive(String serverAddress) async =>
      await expiresAt(serverAddress) != null;

  /// When the devices come back on blocking (ms since epoch, 0 = no end), or
  /// null when no per-device disable is running.
  static Future<int?> expiresAt(String serverAddress) async {
    if (!isSupported) return null;
    try {
      final raw = await _channel.invokeMapMethod<String, dynamic>(
        'getDeviceBypass',
        {'serverId': serverAddress},
      );
      if (raw?['active'] != true) return null;
      return (raw?['expiresAtMs'] as num?)?.toInt() ?? 0;
    } catch (e) {
      logger.w('DeviceBypass expiresAt failed: $e');
      return null;
    }
  }

  /// Takes the chosen devices off blocking for [seconds] (0 = until enabled).
  static Future<DeviceBypassResult> disable(
    String serverAddress,
    int seconds,
  ) => _run('disableDevices', {'serverId': serverAddress, 'seconds': seconds});

  /// Puts the devices back on blocking.
  static Future<DeviceBypassResult> restore(String serverAddress) =>
      _run('restoreDevices', {'serverId': serverAddress});

  static Future<DeviceBypassResult> _run(
    String method,
    Map<String, Object> args,
  ) async {
    if (!isSupported) return DeviceBypassResult.failed;
    try {
      final raw = await _channel.invokeMethod<String>(method, args);
      return DeviceBypassResult.values.firstWhere(
        (r) => r.name == raw,
        orElse: () => DeviceBypassResult.failed,
      );
    } catch (e) {
      logger.w('DeviceBypass $method failed: $e');
      return DeviceBypassResult.failed;
    }
  }

  /// The Pi-hole client to use for a network device: its MAC address, or
  /// its IP when Pi-hole has no MAC for it (hwaddr "ip-<address>").
  static String clientIdFor(String hwaddr, List<String> ips) {
    if (hwaddr.startsWith('ip-')) return hwaddr.substring(3);
    if (hwaddr.isEmpty || hwaddr == '00:00:00:00:00:00') {
      return ips.isNotEmpty ? ips.first : hwaddr;
    }
    return hwaddr.toLowerCase();
  }
}
