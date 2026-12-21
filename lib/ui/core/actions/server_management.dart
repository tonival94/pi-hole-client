import 'package:flutter/material.dart';
import 'package:pi_hole_client/data/repositories/api/interfaces/repository_bundle.dart';
import 'package:pi_hole_client/domain/model/enums.dart';
import 'package:pi_hole_client/ui/core/l10n/generated/app_localizations.dart';
import 'package:pi_hole_client/ui/core/ui/helpers/snackbar.dart';
import 'package:pi_hole_client/ui/core/ui/modals/process_modal.dart';
import 'package:pi_hole_client/ui/core/view_models/app_config_viewmodel.dart';
import 'package:pi_hole_client/ui/core/view_models/servers_viewmodel.dart';
import 'package:pi_hole_client/utils/access_timer.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';
import 'package:pi_hole_client/utils/widget_channel.dart';
import 'package:provider/provider.dart';

Future<void> enableServer(BuildContext context) async {
  final serversViewModel = Provider.of<ServersViewModel>(
    context,
    listen: false,
  );
  final appConfigViewModel = Provider.of<AppConfigViewModel>(
    context,
    listen: false,
  );
  final bundle = Provider.of<RepositoryBundle?>(context, listen: false);
  if (bundle == null) return;

  final serverAddress = serversViewModel.selectedServer?.address;

  // Devices taken off blocking (Disable timers > Devices): put them back.
  if (serversViewModel.deviceBypassActive && serverAddress != null) {
    final restored = await _restoreDevices(context, serverAddress);
    if (!restored || !context.mounted) return;
    // Pi-hole itself was on: nothing else to enable.
    if (serversViewModel.selectedServerBlockingEnabled ?? true) return;
  }

  final process = ProcessModal(context: context);
  process.open(AppLocalizations.of(context).enablingServer);
  final result = await bundle.dns.enableBlocking();
  process.close();

  if (!context.mounted) return;

  result.fold(
    (blocking) {
      serversViewModel.updateselectedServerStatus(
        blocking.status == DnsBlockingStatus.enabled,
      );
      showSuccessSnackBar(
        context: context,
        appConfigViewModel: appConfigViewModel,
        label: AppLocalizations.of(context).serverEnabled,
      );
    },
    (error) {
      showErrorSnackBar(
        context: context,
        appConfigViewModel: appConfigViewModel,
        label: AppLocalizations.of(context).couldntEnableServer,
      );
    },
  );

  if (result.isSuccess() && serverAddress != null) {
    await WidgetChannel.sendBlockingUpdated(serverAddress: serverAddress);
  }
}

Future<void> disableServer(int time, BuildContext context) async {
  final serversViewModel = Provider.of<ServersViewModel>(
    context,
    listen: false,
  );
  final appConfigViewModel = Provider.of<AppConfigViewModel>(
    context,
    listen: false,
  );
  final bundle = Provider.of<RepositoryBundle?>(context, listen: false);
  if (bundle == null) return;

  final serverAddress = serversViewModel.selectedServer?.address;

  // Internet access timer: Pi-hole can be disabled at most once every Y hours.
  if (await showAccessTimerCooldownIfActive(context)) return;
  if (!context.mounted) return;

  // Devices chosen in Disable timers: take only those off blocking.
  if (serverAddress != null) {
    final devices = await DeviceBypass.getDevices(serverAddress);
    if (!context.mounted) return;
    if (devices.isNotEmpty) {
      await _disableDevices(context, serverAddress, time, devices.length);
      return;
    }
  }

  final process = ProcessModal(context: context);
  process.open(AppLocalizations.of(context).disablingServer);
  final result = await bundle.dns.disableBlocking(time);
  if (result.isSuccess()) {
    await AccessTimer.recordDisable();
  }
  process.close();

  if (!context.mounted) return;

  result.fold(
    (blocking) {
      serversViewModel.updateselectedServerStatus(false);
      showSuccessSnackBar(
        context: context,
        appConfigViewModel: appConfigViewModel,
        label: AppLocalizations.of(context).serverDisabled,
      );
    },
    (error) {
      showErrorSnackBar(
        context: context,
        appConfigViewModel: appConfigViewModel,
        label: AppLocalizations.of(context).couldntDisableServer,
      );
    },
  );

  if (result.isSuccess() && serverAddress != null) {
    await WidgetChannel.sendBlockingUpdated(serverAddress: serverAddress);
    if (time > 0) {
      await WidgetChannel.scheduleBlockingRefresh(
        serverAddress: serverAddress,
        delaySeconds: time,
      );
    }
  }
}

/// Internet access timer: if Pi-hole can't be disabled yet (cooldown), shows
/// "Pi-hole can be disabled again in ..." and returns true. Local check only,
/// so it works also when Pi-hole is unreachable.
Future<bool> showAccessTimerCooldownIfActive(BuildContext context) async {
  final accessTimer = await AccessTimer.get();
  if (accessTimer.canDisable || !context.mounted) return false;
  showErrorSnackBar(
    context: context,
    appConfigViewModel: Provider.of<AppConfigViewModel>(context, listen: false),
    label: AppLocalizations.of(context).accessTimerCooldownActive(
      AccessTimer.formatRemaining(accessTimer.cooldownRemaining),
    ),
  );
  return true;
}

/// Shows "Pi-hole is unreachable. Check your connection."
void showPiholeUnreachable(BuildContext context) {
  showErrorSnackBar(
    context: context,
    appConfigViewModel: Provider.of<AppConfigViewModel>(context, listen: false),
    label: AppLocalizations.of(context).accessTimerUnreachable,
  );
}

/// Takes the devices chosen in Disable timers off blocking for [time] seconds
/// (0 = until enabled). Pi-hole stays enabled for everyone else.
Future<void> _disableDevices(
  BuildContext context,
  String serverAddress,
  int time,
  int count,
) async {
  final serversViewModel = context.read<ServersViewModel>();
  final appConfigViewModel = context.read<AppConfigViewModel>();
  final loc = AppLocalizations.of(context);

  final process = ProcessModal(context: context);
  process.open(loc.disablingServer);
  final result = await DeviceBypass.disable(serverAddress, time);
  if (result == DeviceBypassResult.ok) {
    await AccessTimer.recordDisable();
  }
  process.close();

  if (!context.mounted) return;

  if (result == DeviceBypassResult.ok) {
    serversViewModel.setDeviceBypassActive(true);
    showSuccessSnackBar(
      context: context,
      appConfigViewModel: appConfigViewModel,
      label: loc.devicesDisabled(count),
    );
  } else {
    showErrorSnackBar(
      context: context,
      appConfigViewModel: appConfigViewModel,
      label: _deviceErrorLabel(result, loc) ?? loc.couldntDisableServer,
    );
  }
}

/// Puts the devices back on blocking. Returns true when it worked.
Future<bool> _restoreDevices(BuildContext context, String serverAddress) async {
  final serversViewModel = context.read<ServersViewModel>();
  final appConfigViewModel = context.read<AppConfigViewModel>();
  final loc = AppLocalizations.of(context);

  final process = ProcessModal(context: context);
  process.open(loc.enablingServer);
  final result = await DeviceBypass.restore(serverAddress);
  process.close();

  if (!context.mounted) return false;

  if (result != DeviceBypassResult.ok) {
    showErrorSnackBar(
      context: context,
      appConfigViewModel: appConfigViewModel,
      label: _deviceErrorLabel(result, loc) ?? loc.couldntEnableServer,
    );
    return false;
  }

  serversViewModel.setDeviceBypassActive(false);
  showSuccessSnackBar(
    context: context,
    appConfigViewModel: appConfigViewModel,
    label: loc.serverEnabled,
  );
  return true;
}

String? _deviceErrorLabel(DeviceBypassResult result, AppLocalizations loc) =>
    switch (result) {
      DeviceBypassResult.unreachable => loc.accessTimerUnreachable,
      DeviceBypassResult.auth => loc.devicesSessionExpired,
      _ => null,
    };
