import 'package:flutter/material.dart';
import 'package:pi_hole_client/data/repositories/api/interfaces/repository_bundle.dart';
import 'package:pi_hole_client/domain/model/network/network.dart';
import 'package:pi_hole_client/ui/core/l10n/generated/app_localizations.dart';
import 'package:pi_hole_client/ui/core/ui/helpers/snackbar.dart';
import 'package:pi_hole_client/ui/core/view_models/app_config_viewmodel.dart';
import 'package:pi_hole_client/utils/device_bypass.dart';
import 'package:provider/provider.dart';

/// A row of the device list.
@visibleForTesting
class DevicePickerRow {
  const DevicePickerRow({
    required this.device,
    required this.details,
    required this.isThisPhone,
  });

  final BypassDevice device;
  final String details;
  final bool isThisPhone;
}

/// Disable timers > Devices: the devices that the widget and the disable
/// button take off blocking. Lists the devices Pi-hole has seen, with this
/// phone first.
class DevicePickerScreen extends StatefulWidget {
  const DevicePickerScreen({required this.serverAddress, super.key});

  final String serverAddress;

  @override
  State<DevicePickerScreen> createState() => _DevicePickerScreenState();
}

class _DevicePickerScreenState extends State<DevicePickerScreen> {
  List<DevicePickerRow>? _rows;
  final Set<BypassDevice> _selected = {};
  bool _loadFailed = false;
  bool _saving = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final bundle = context.read<RepositoryBundle?>();
    final saved = await DeviceBypass.getDevices(widget.serverAddress);
    final devicesResult = await bundle?.network.fetchDevices();
    final clientResult = await bundle?.ftl.fetchInfoClient();
    if (!mounted) return;

    final devices = devicesResult?.getOrNull();
    if (devices == null) {
      setState(() {
        _selected.addAll(saved);
        _rows = _savedOnly(saved);
        _loadFailed = true;
      });
      return;
    }

    final rows = buildRows(
      devices,
      thisPhoneAddress: clientResult?.getOrNull()?.addr,
      thisPhoneLabel: AppLocalizations.of(context).devicePickerThisPhone,
    );
    // Devices chosen before but not seen by Pi-hole any more.
    for (final device in saved) {
      if (rows.every((r) => r.device != device)) {
        rows.add(
          DevicePickerRow(
            device: device,
            details: device.id,
            isThisPhone: false,
          ),
        );
      }
    }
    setState(() {
      _selected.addAll(saved);
      _rows = rows;
    });
  }

  List<DevicePickerRow> _savedOnly(List<BypassDevice> saved) => [
    for (final device in saved)
      DevicePickerRow(device: device, details: device.id, isThisPhone: false),
  ];

  Future<void> _save() async {
    setState(() => _saving = true);
    final rows = _rows ?? const <DevicePickerRow>[];
    final ordered = [
      for (final row in rows)
        if (_selected.contains(row.device)) row.device,
    ];
    final ok = await DeviceBypass.setDevices(widget.serverAddress, ordered);
    if (!mounted) return;
    setState(() => _saving = false);
    final loc = AppLocalizations.of(context);
    final appConfigViewModel = context.read<AppConfigViewModel>();
    if (ok) {
      showSuccessSnackBar(
        context: context,
        appConfigViewModel: appConfigViewModel,
        label: loc.devicePickerSaved,
      );
      Navigator.of(context).pop(ordered);
    } else {
      showErrorSnackBar(
        context: context,
        appConfigViewModel: appConfigViewModel,
        label: loc.devicePickerNotSaved,
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final loc = AppLocalizations.of(context);
    final rows = _rows;

    final Widget body;
    if (rows == null) {
      body = const Center(child: CircularProgressIndicator());
    } else {
      body = ListView(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
            child: Text(
              loc.disableTimersDevicesHelper,
              style: Theme.of(context).textTheme.bodySmall,
            ),
          ),
          if (_loadFailed)
            ListTile(
              leading: const Icon(Icons.error_outline_rounded),
              title: Text(loc.devicePickerLoadError),
            )
          else if (rows.isEmpty)
            ListTile(title: Text(loc.devicePickerEmpty)),
          for (final row in rows)
            CheckboxListTile(
              key: ValueKey('device-${row.device.id}'),
              value: _selected.contains(row.device),
              secondary: Icon(
                row.isThisPhone
                    ? Icons.smartphone_rounded
                    : Icons.devices_other_rounded,
              ),
              title: Text(row.device.label),
              subtitle: Text(row.details),
              onChanged: (value) => setState(() {
                if (value ?? false) {
                  _selected.add(row.device);
                } else {
                  _selected.remove(row.device);
                }
              }),
            ),
          Padding(
            padding: const EdgeInsets.all(16),
            child: FilledButton(
              onPressed: _saving ? null : _save,
              child: Text(loc.save),
            ),
          ),
        ],
      );
    }

    return Scaffold(
      appBar: AppBar(title: Text(loc.devicePickerTitle)),
      body: SafeArea(child: body),
    );
  }
}

/// Turns Pi-hole's network devices into rows: one per device, this phone
/// first, then the most recently active.
@visibleForTesting
List<DevicePickerRow> buildRows(
  List<Device> devices, {
  required String? thisPhoneAddress,
  required String thisPhoneLabel,
}) {
  final sorted = [...devices]
    ..sort((a, b) => b.lastQuery.compareTo(a.lastQuery));
  final rows = <DevicePickerRow>[];
  final seen = <String>{};
  for (final device in sorted) {
    final ips = [for (final ip in device.ips) ip.ip];
    final id = DeviceBypass.clientIdFor(device.hwaddr, ips);
    if (id.isEmpty || !seen.add(id)) continue;
    final isThisPhone =
        thisPhoneAddress != null && ips.contains(thisPhoneAddress);
    final name = device.ips
        .map((ip) => ip.name)
        .firstWhere((n) => n != null && n.isNotEmpty, orElse: () => null);
    final vendor = device.macVendor;
    final baseLabel =
        name ?? (vendor != null && vendor.isNotEmpty ? vendor : id);
    final label = isThisPhone ? '$thisPhoneLabel ($baseLabel)' : baseLabel;
    final details = [
      if (!device.hwaddr.startsWith('ip-')) device.hwaddr,
      ...ips.take(3),
    ].join(' · ');
    rows.add(
      DevicePickerRow(
        device: BypassDevice(id: id, label: label),
        details: details,
        isThisPhone: isThisPhone,
      ),
    );
  }
  return [
    ...rows.where((r) => r.isThisPhone),
    ...rows.where((r) => !r.isThisPhone),
  ];
}
