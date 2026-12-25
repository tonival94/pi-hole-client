import 'dart:async';

import 'package:flutter/material.dart';
import 'package:pi_hole_client/data/repositories/api/interfaces/repository_bundle.dart';
import 'package:pi_hole_client/ui/core/view_models/servers_viewmodel.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';
import 'package:provider/provider.dart';

/// Time left as 42:15, or 1:05:12 from one hour up. Rounded up, so a
/// countdown just started shows the full time and 00:00 only at the end.
String formatCountdown(Duration left) {
  final total = left.isNegative ? 0 : (left.inMilliseconds + 999) ~/ 1000;
  final hours = total ~/ 3600;
  final minutes = (total % 3600) ~/ 60;
  final seconds = total % 60;
  final ss = seconds.toString().padLeft(2, '0');
  if (hours > 0) {
    return '$hours:${minutes.toString().padLeft(2, '0')}:$ss';
  }
  return '${minutes.toString().padLeft(2, '0')}:$ss';
}

/// The disable/enable button at the bottom right of the home screen.
///
/// While Pi-hole (or the chosen devices) is disabled it grows and shows the
/// time left until blocking comes back (42:15), or ∞ when there is no end.
class DisableFab extends StatefulWidget {
  const DisableFab({required this.onPressed, super.key});

  final VoidCallback onPressed;

  @override
  State<DisableFab> createState() => _DisableFabState();
}

class _DisableFabState extends State<DisableFab> {
  /// What the countdown was loaded for: server, devices or Pi-hole.
  String? _loadedFor;

  /// End of the disable; null with [_indefinite] or while unknown.
  DateTime? _endsAt;
  bool _indefinite = false;
  Timer? _ticker;

  @override
  void dispose() {
    _ticker?.cancel();
    super.dispose();
  }

  void _reset() {
    _ticker?.cancel();
    _ticker = null;
    _endsAt = null;
    _indefinite = false;
  }

  Future<void> _load(String key, String address, bool devices) async {
    _loadedFor = key;
    _reset();
    int? endsAtMs;
    if (devices) {
      endsAtMs = await DeviceBypass.expiresAt(address);
    } else {
      final result = await context
          .read<RepositoryBundle?>()
          ?.dns
          .fetchBlockingStatus();
      final blocking = result?.getOrNull();
      if (blocking != null) {
        final timer = blocking.timer;
        endsAtMs = timer == null || timer <= 0
            ? 0
            : DateTime.now().millisecondsSinceEpoch + timer * 1000;
      }
    }
    if (!mounted || _loadedFor != key || endsAtMs == null) return;
    setState(() {
      if (endsAtMs == 0) {
        _indefinite = true;
      } else {
        _endsAt = DateTime.fromMillisecondsSinceEpoch(endsAtMs!);
        _ticker = Timer.periodic(const Duration(seconds: 1), (_) {
          if (mounted) setState(() {});
        });
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final servers = context.watch<ServersViewModel>();
    final address = servers.selectedServer?.address;
    final disabled = servers.selectedServerEnabled == false;

    if (!disabled || address == null) {
      if (_loadedFor != null) {
        _loadedFor = null;
        _reset();
      }
      return FloatingActionButton(
        onPressed: widget.onPressed,
        child: const Icon(Icons.shield_rounded),
      );
    }

    final devices = servers.deviceBypassActive;
    final key = '$address|$devices';
    if (_loadedFor != key) {
      unawaited(_load(key, address, devices));
    }

    final endsAt = _endsAt;
    final String? label = _indefinite
        ? '∞'
        : endsAt == null
        ? null
        : formatCountdown(endsAt.difference(DateTime.now()));
    final colors = Theme.of(context).colorScheme;
    const icon = Icon(Icons.remove_moderator_rounded);

    if (label == null) {
      return FloatingActionButton(
        onPressed: widget.onPressed,
        backgroundColor: colors.errorContainer,
        foregroundColor: colors.onErrorContainer,
        child: icon,
      );
    }
    return FloatingActionButton.extended(
      key: const Key('disableFabCountdown'),
      onPressed: widget.onPressed,
      backgroundColor: colors.errorContainer,
      foregroundColor: colors.onErrorContainer,
      icon: icon,
      label: Text(
        label,
        style: TextStyle(
          fontSize: label == '∞' ? 26 : 18,
          fontWeight: FontWeight.bold,
          fontFeatures: const [FontFeature.tabularFigures()],
        ),
      ),
    );
  }
}
