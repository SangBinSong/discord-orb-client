import 'dart:async';

import 'package:flutter/services.dart';

import '../app.dart';
import '../contracts/orb_window_controller.dart';
import '../core/device_identity_store.dart';
import '../models/message_models.dart';
import '../models/orb_error.dart';

/// Android implementation of [OrbWindowController] backed by the
/// `discord_orb/window` [MethodChannel].
class AndroidOrbWindowController implements OrbWindowController {
  AndroidOrbWindowController({MethodChannel? channel})
      : _channel = channel ?? const MethodChannel(OrbPlatformChannels.window) {
    _channel.setMethodCallHandler(_handleNativeMethodCall);
  }

  final MethodChannel _channel;
  final StreamController<void> _lockOrSleepController =
      StreamController<void>.broadcast();
  final StreamController<void> _panelDismissController =
      StreamController<void>.broadcast();
  final StreamController<void> _toastTappedController =
      StreamController<void>.broadcast();
  final StreamController<String> _toastDismissedController =
      StreamController<String>.broadcast();
  final StreamController<bool> _toastEnabledToggledController =
      StreamController<bool>.broadcast();
  final StreamController<ChatListLayout> _toastLayoutToggledController =
      StreamController<ChatListLayout>.broadcast();
  final StreamController<bool> _panelPinnedToggledController =
      StreamController<bool>.broadcast();
  final StreamController<ChatListLayout> _chatListLayoutToggledController =
      StreamController<ChatListLayout>.broadcast();

  bool _disposed = false;
  bool _overlayActive = false;
  bool _isPanelPinned = true;
  bool _isToastNotificationsEnabled = true;
  ChatListLayout _toastLayout = ChatListLayout.standard;
  double _orbSize = DeviceIdentityStore.defaultOrbSize;
  double _toastFontScale = DeviceIdentityStore.defaultToastFontScale;

  bool get isPanelPinned => _isPanelPinned;
  bool get isToastNotificationsEnabled => _isToastNotificationsEnabled;
  ChatListLayout get toastLayout => _toastLayout;
  double get orbSize => _orbSize;
  double get toastFontScale => _toastFontScale;

  @override
  bool get usesNativeWindowDrag => false;

  @override
  bool get usesNativeToastOverlay => true;

  @override
  bool get usesNativePanelOverlay => true;

  @override
  bool get keepsBackgroundStreamWhenPaused => _overlayActive;

  @override
  Future<bool> hasOverlayPermission() async {
    final granted = await _channel.invokeMethod<bool>('hasOverlayPermission');
    return granted ?? false;
  }

  @override
  Future<void> openOverlayPermissionSettings() {
    return _channel.invokeMethod<void>('openOverlayPermissionSettings');
  }

  @override
  Future<bool> hasNotificationPermission() async {
    final granted =
        await _channel.invokeMethod<bool>('hasNotificationPermission');
    return granted ?? false;
  }

  @override
  Future<bool> requestNotificationPermission() async {
    final granted =
        await _channel.invokeMethod<bool>('requestNotificationPermission');
    return granted ?? false;
  }

  @override
  Future<bool> isIgnoringBatteryOptimizations() async {
    final ignoring =
        await _channel.invokeMethod<bool>('isIgnoringBatteryOptimizations');
    return ignoring ?? false;
  }

  @override
  Future<void> openBatteryOptimizationSettings() {
    return _channel.invokeMethod<void>('openBatteryOptimizationSettings');
  }

  @override
  Future<void> openAppDetailsSettings() {
    return _channel.invokeMethod<void>('openAppDetailsSettings');
  }

  @override
  Future<void> showCollapsedOrb() async {
    await _channel.invokeMethod<void>('showCollapsedOrb');
    _overlayActive = true;
  }

  @override
  Future<OrbPanelExpandDirection> expandPanel(Size size) async {
    if (!size.width.isFinite ||
        !size.height.isFinite ||
        size.width <= 0 ||
        size.height <= 0) {
      throw ArgumentError.value(
        size,
        'size',
        'Panel size must have positive finite dimensions',
      );
    }
    final result = await _channel.invokeMethod<dynamic>(
      'expandPanel',
      <String, double>{
        'width': size.width,
        'height': size.height,
      },
    );
    return OrbPanelExpandDirection.fromWireValue(result);
  }

  @override
  Future<OrbPanelExpandDirection> showToastOverlay(Size size) async {
    final result = await _channel.invokeMethod<Object?>(
      'showToastOverlay',
      <String, double>{'width': size.width, 'height': size.height},
    );
    return OrbPanelExpandDirection.fromWireValue(result);
  }

  @override
  Future<void> updateToastStack({
    required List<ChannelMessagePreview> messages,
    required int maxVisibleCount,
    String? channelName,
    bool compact = false,
    double fontScale = DeviceIdentityStore.defaultToastFontScale,
  }) async {
    final clampedScale = DeviceIdentityStore.clampToastFontScale(fontScale);
    _toastFontScale = clampedScale;
    await _channel.invokeMethod<void>('updateToastStack', <String, Object?>{
      'messages': messages.map((message) => message.toJson()).toList(),
      'maxVisibleCount': maxVisibleCount,
      'channelName': channelName,
      'compact': compact,
      'fontScale': clampedScale,
    });
  }

  @override
  Future<void> hideToastStack() =>
      _channel.invokeMethod<void>('hideToastStack');

  @override
  Future<void> updatePanelState({
    required OrbPreviewState state,
    required List<ChannelMessagePreview> messages,
    String? channelName,
    String? guildName,
    ChatListLayout layout = ChatListLayout.standard,
    bool isPinned = true,
    bool toastNotificationsEnabled = true,
    String? errorMessage,
    int? retryAfterSeconds,
  }) async {
    await _channel.invokeMethod<void>('updatePanelState', <String, Object?>{
      'state': state.name,
      'messages': messages.map((message) => message.toJson()).toList(),
      'channelName': channelName,
      'guildName': guildName,
      'compact': layout == ChatListLayout.compact,
      'isPinned': isPinned,
      'toastNotificationsEnabled': toastNotificationsEnabled,
      'errorMessage': errorMessage,
      'retryAfterSeconds': retryAfterSeconds,
    });
  }

  @override
  Future<void> setUnreadCount(int count) =>
      _channel.invokeMethod<void>('setUnreadCount', count < 0 ? 0 : count);

  @override
  Future<void> collapsePanel() {
    return _channel.invokeMethod<void>('collapsePanel');
  }

  @override
  Future<void> hideOrb() async {
    await _channel.invokeMethod<void>('hideOrb');
    _overlayActive = false;
  }

  @override
  Future<void> setPanelPinned(bool pinned) async {
    _isPanelPinned = pinned;
    await _channel.invokeMethod<void>(
      'setPanelPinned',
      <String, Object?>{'pinned': pinned},
    );
  }

  @override
  Future<void> setToastNotificationsEnabled(bool enabled) async {
    _isToastNotificationsEnabled = enabled;
    await _channel.invokeMethod<void>(
      'setToastNotificationsEnabled',
      <String, Object?>{'enabled': enabled},
    );
  }

  @override
  Future<void> setToastLayout(ChatListLayout layout) async {
    _toastLayout = layout;
    await _channel.invokeMethod<void>(
      'setToastLayout',
      <String, Object?>{'compact': layout == ChatListLayout.compact},
    );
  }

  @override
  Future<void> setOrbSize(double size) async {
    final clamped = DeviceIdentityStore.clampOrbSize(size);
    _orbSize = clamped;
    await _channel.invokeMethod<void>(
      'setOrbSize',
      <String, Object?>{'size': clamped},
    );
  }

  @override
  Future<void> setToastFontScale(double scale) async {
    final clamped = DeviceIdentityStore.clampToastFontScale(scale);
    _toastFontScale = clamped;
    await _channel.invokeMethod<void>(
      'setToastFontScale',
      <String, Object?>{'scale': clamped},
    );
  }

  @override
  Future<void> quitApp() async {
    try {
      await _channel.invokeMethod<void>('quitApp');
    } on MissingPluginException {
      await SystemNavigator.pop();
    }
  }

  @override
  Future<void> startOrbDrag() async {}

  @override
  Future<void> startPanelResize(PanelResizeEdge edge) async {}

  @override
  Future<void> moveOrbBy(Offset delta) async {}

  @override
  Future<void> showMainWindow() =>
      _channel.invokeMethod<void>('showMainWindow');

  @override
  Stream<void> get onLockOrSleep => _lockOrSleepController.stream;

  @override
  Stream<void> get onPanelDismissRequested => _panelDismissController.stream;

  @override
  Stream<void> get onToastTapped => _toastTappedController.stream;

  @override
  Stream<String> get onToastDismissed => _toastDismissedController.stream;

  @override
  Stream<bool> get onToastEnabledToggled =>
      _toastEnabledToggledController.stream;

  @override
  Stream<ChatListLayout> get onToastLayoutToggled =>
      _toastLayoutToggledController.stream;

  @override
  Stream<bool> get onPanelPinnedToggled =>
      _panelPinnedToggledController.stream;

  @override
  Stream<ChatListLayout> get onChatListLayoutToggled =>
      _chatListLayoutToggledController.stream;

  static bool? _decodeBoolArg(Object? args, String key) {
    if (args is Map<Object?, Object?>) {
      final raw = args[key];
      return raw is bool ? raw : null;
    }
    return args is bool ? args : null;
  }

  Future<dynamic> _handleNativeMethodCall(MethodCall call) async {
    if (_disposed) {
      return null;
    }

    switch (call.method) {
      case 'onLockOrSleep':
        _overlayActive = false;
        _lockOrSleepController.add(null);
        return null;
      case 'onPanelDismissRequested':
        _panelDismissController.add(null);
        return null;
      case 'onToastTapped':
        _toastTappedController.add(null);
        return null;
      case 'onToastDismissed':
        final args = call.arguments;
        final id = args is Map<Object?, Object?> ? args['messageId'] : args;
        if (id is String && id.isNotEmpty) _toastDismissedController.add(id);
        return null;
      case 'onToastEnabledToggled':
        final enabled = _decodeBoolArg(call.arguments, 'enabled');
        if (enabled != null) {
          _isToastNotificationsEnabled = enabled;
          _toastEnabledToggledController.add(enabled);
        }
        return null;
      case 'onToastLayoutToggled':
        final compact = _decodeBoolArg(call.arguments, 'compact');
        if (compact != null) {
          final layout =
              compact ? ChatListLayout.compact : ChatListLayout.standard;
          _toastLayout = layout;
          _toastLayoutToggledController.add(layout);
        }
        return null;
      case 'onPanelPinnedToggled':
        final pinned = _decodeBoolArg(call.arguments, 'pinned');
        if (pinned != null) {
          _isPanelPinned = pinned;
          _panelPinnedToggledController.add(pinned);
        }
        return null;
      case 'onChatListLayoutToggled':
        final compact = _decodeBoolArg(call.arguments, 'compact');
        if (compact != null) {
          _chatListLayoutToggledController.add(
            compact ? ChatListLayout.compact : ChatListLayout.standard,
          );
        }
        return null;
      default:
        throw MissingPluginException(
          'Unhandled method ${call.method} on ${_channel.name}',
        );
    }
  }

  @override
  Future<void> dispose() async {
    if (_disposed) return;
    _disposed = true;
    _channel.setMethodCallHandler(null);
    await _lockOrSleepController.close();
    await _panelDismissController.close();
    await _toastTappedController.close();
    await _toastDismissedController.close();
    await _toastEnabledToggledController.close();
    await _toastLayoutToggledController.close();
    await _panelPinnedToggledController.close();
    await _chatListLayoutToggledController.close();
  }
}
