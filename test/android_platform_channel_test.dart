import 'dart:async';

import 'package:discord_orb/app.dart';
import 'package:discord_orb/contracts/orb_window_controller.dart';
import 'package:discord_orb/models/message_models.dart';
import 'package:discord_orb/models/orb_error.dart';
import 'package:discord_orb/platform/android_orb_window_controller.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const channelName = OrbPlatformChannels.window;
  const channel = MethodChannel(channelName);
  const codec = StandardMethodCodec();

  late List<MethodCall> recordedCalls;
  late bool mockOverlayPermission;
  late bool returnNullPermission;
  late bool mockNotificationPermission;
  late bool mockRequestNotificationPermissionResult;
  late bool mockIgnoringBatteryOptimizations;
  late bool returnNullAndroidPermissionBool;

  setUp(() {
    recordedCalls = <MethodCall>[];
    mockOverlayPermission = true;
    returnNullPermission = false;
    mockNotificationPermission = true;
    mockRequestNotificationPermissionResult = true;
    mockIgnoringBatteryOptimizations = false;
    returnNullAndroidPermissionBool = false;

    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (MethodCall call) async {
      recordedCalls.add(call);
      switch (call.method) {
        case 'hasOverlayPermission':
          return returnNullPermission ? null : mockOverlayPermission;
        case 'hasNotificationPermission':
          return returnNullAndroidPermissionBool
              ? null
              : mockNotificationPermission;
        case 'requestNotificationPermission':
          return returnNullAndroidPermissionBool
              ? null
              : mockRequestNotificationPermissionResult;
        case 'isIgnoringBatteryOptimizations':
          return returnNullAndroidPermissionBool
              ? null
              : mockIgnoringBatteryOptimizations;
        case 'openOverlayPermissionSettings':
        case 'openBatteryOptimizationSettings':
        case 'openAppDetailsSettings':
        case 'showCollapsedOrb':
          return null;
        case 'expandPanel':
          return 'above';
        case 'showToastOverlay':
          return 'above';
        case 'updateToastStack':
        case 'hideToastStack':
        case 'updatePanelState':
        case 'setUnreadCount':
        case 'setPanelPinned':
        case 'setToastNotificationsEnabled':
        case 'setToastLayout':
        case 'setOrbSize':
        case 'setToastFontScale':
        case 'showMainWindow':
        case 'collapsePanel':
        case 'hideOrb':
        case 'quitApp':
          return null;
        default:
          throw MissingPluginException('Unexpected method: ${call.method}');
      }
    });
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  Future<ByteData?> simulateNativeCall(String method, [dynamic arguments]) {
    final completer = Completer<ByteData?>();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .handlePlatformMessage(
      channelName,
      codec.encodeMethodCall(MethodCall(method, arguments)),
      completer.complete,
    );
    return completer.future;
  }

  group('AndroidOrbWindowController', () {
    test('forwards all outgoing window MethodChannel calls and arguments',
        () async {
      final controller = AndroidOrbWindowController();
      addTearDown(controller.dispose);

      expect(controller.usesNativeWindowDrag, isFalse);
      expect(controller.usesNativeToastOverlay, isTrue);
      expect(controller.usesNativePanelOverlay, isTrue);
      mockOverlayPermission = true;
      expect(await controller.hasOverlayPermission(), isTrue);

      mockOverlayPermission = false;
      expect(await controller.hasOverlayPermission(), isFalse);

      returnNullPermission = true;
      expect(await controller.hasOverlayPermission(), isFalse);

      await controller.openOverlayPermissionSettings();
      await controller.showCollapsedOrb();
      expect(controller.keepsBackgroundStreamWhenPaused, isTrue);
      expect(
        await controller.expandPanel(const Size(340, 460)),
        OrbPanelExpandDirection.above,
      );
      expect(
        await controller.showToastOverlay(const Size(300, 168)),
        OrbPanelExpandDirection.above,
      );
      await controller.updateToastStack(
        messages: const <ChannelMessagePreview>[],
        maxVisibleCount: 3,
      );
      await controller.hideToastStack();
      await controller.collapsePanel();
      await controller.hideOrb();
      expect(controller.keepsBackgroundStreamWhenPaused, isFalse);
      await controller.setPanelPinned(false);
      expect(controller.isPanelPinned, isFalse);
      await controller.setPanelPinned(true);
      expect(controller.isPanelPinned, isTrue);
      await controller.setToastNotificationsEnabled(false);
      expect(controller.isToastNotificationsEnabled, isFalse);
      await controller.setToastNotificationsEnabled(true);
      expect(controller.isToastNotificationsEnabled, isTrue);
      await controller.setToastLayout(ChatListLayout.compact);
      expect(controller.toastLayout, ChatListLayout.compact);
      await controller.setToastLayout(ChatListLayout.standard);
      expect(controller.toastLayout, ChatListLayout.standard);
      await controller.quitApp();
      await controller.startOrbDrag();
      await controller.startPanelResize(PanelResizeEdge.bottomRight);
      await controller.moveOrbBy(const Offset(10, 20));
      await controller.showMainWindow();

      expect(
        recordedCalls.map((MethodCall c) => c.method).toList(),
        <String>[
          'hasOverlayPermission',
          'hasOverlayPermission',
          'hasOverlayPermission',
          'openOverlayPermissionSettings',
          'showCollapsedOrb',
          'expandPanel',
          'showToastOverlay',
          'updateToastStack',
          'hideToastStack',
          'collapsePanel',
          'hideOrb',
          'setPanelPinned',
          'setPanelPinned',
          'setToastNotificationsEnabled',
          'setToastNotificationsEnabled',
          'setToastLayout',
          'setToastLayout',
          'quitApp',
          'showMainWindow',
        ],
      );
      expect(
        recordedCalls[5].arguments,
        <String, double>{'width': 340.0, 'height': 460.0},
      );
      expect(recordedCalls[11].arguments, <String, Object?>{'pinned': false});
      expect(recordedCalls[12].arguments, <String, Object?>{'pinned': true});
      expect(recordedCalls[13].arguments, <String, Object?>{'enabled': false});
      expect(recordedCalls[14].arguments, <String, Object?>{'enabled': true});
      expect(recordedCalls[15].arguments, <String, Object?>{'compact': true});
      expect(recordedCalls[16].arguments, <String, Object?>{'compact': false});
    });

    test('forwards updatePanelState and emits native panel/menu toggle events',
        () async {
      final controller = AndroidOrbWindowController();
      addTearDown(controller.dispose);

      final message = ChannelMessagePreview(
        id: 'm42',
        authorName: 'Alice',
        authorAvatarUrl: 'https://cdn.example.com/a.png',
        timestamp: DateTime.utc(2026, 12, 3, 10, 15),
        content: 'Live panel sync',
      );
      await controller.updatePanelState(
        state: OrbPreviewState.loaded,
        messages: <ChannelMessagePreview>[message],
        channelName: 'general',
        guildName: 'Test Guild',
        layout: ChatListLayout.compact,
        isPinned: false,
        toastNotificationsEnabled: false,
      );

      expect(recordedCalls, hasLength(1));
      expect(recordedCalls.single.method, 'updatePanelState');
      expect(recordedCalls.single.arguments, <String, Object?>{
        'state': 'loaded',
        'messages': <Map<String, Object?>>[message.toJson()],
        'channelName': 'general',
        'guildName': 'Test Guild',
        'compact': true,
        'isPinned': false,
        'toastNotificationsEnabled': false,
        'errorMessage': null,
        'retryAfterSeconds': null,
      });

      final pinnedEvents = <bool>[];
      final toastEnabledEvents = <bool>[];
      final toastLayoutEvents = <ChatListLayout>[];
      final chatLayoutEvents = <ChatListLayout>[];
      final subs = <StreamSubscription<dynamic>>[
        controller.onPanelPinnedToggled.listen(pinnedEvents.add),
        controller.onToastEnabledToggled.listen(toastEnabledEvents.add),
        controller.onToastLayoutToggled.listen(toastLayoutEvents.add),
        controller.onChatListLayoutToggled.listen(chatLayoutEvents.add),
      ];
      addTearDown(() async {
        for (final sub in subs) {
          await sub.cancel();
        }
      });

      await simulateNativeCall(
        'onPanelPinnedToggled',
        <String, Object?>{'pinned': false},
      );
      await simulateNativeCall('onPanelPinnedToggled', true);
      await simulateNativeCall(
        'onToastEnabledToggled',
        <String, Object?>{'enabled': false},
      );
      await simulateNativeCall('onToastEnabledToggled', true);
      await simulateNativeCall(
        'onToastLayoutToggled',
        <String, Object?>{'compact': true},
      );
      await simulateNativeCall('onToastLayoutToggled', false);
      await simulateNativeCall(
        'onChatListLayoutToggled',
        <String, Object?>{'compact': true},
      );
      await simulateNativeCall('onChatListLayoutToggled', false);
      await Future<void>.delayed(Duration.zero);

      expect(pinnedEvents, <bool>[false, true]);
      expect(controller.isPanelPinned, isTrue);
      expect(toastEnabledEvents, <bool>[false, true]);
      expect(controller.isToastNotificationsEnabled, isTrue);
      expect(
        toastLayoutEvents,
        <ChatListLayout>[ChatListLayout.compact, ChatListLayout.standard],
      );
      expect(controller.toastLayout, ChatListLayout.standard);
      expect(
        chatLayoutEvents,
        <ChatListLayout>[ChatListLayout.compact, ChatListLayout.standard],
      );
    });

    test('forwards toast stack data and reports native toast interactions', () async {
      final controller = AndroidOrbWindowController();
      addTearDown(controller.dispose);
      final tapped = controller.onToastTapped.first;
      final dismissed = controller.onToastDismissed.first;
      final message = ChannelMessagePreview(
        id: 'm1',
        authorName: 'Alice',
        timestamp: DateTime.utc(2026, 12, 3),
        content: 'hello',
      );

      expect(await controller.showToastOverlay(const Size(288, 120)),
          OrbPanelExpandDirection.above);
      await controller.updateToastStack(
        messages: <ChannelMessagePreview>[message],
        maxVisibleCount: 2,
        channelName: 'general',
        compact: true,
        fontScale: 1.30,
      );
      await simulateNativeCall('onToastTapped');
      await simulateNativeCall('onToastDismissed', 'm1');
      await controller.hideToastStack();
      await controller.setUnreadCount(3);

      expect(recordedCalls.map((call) => call.method), <String>[
        'showToastOverlay', 'updateToastStack', 'hideToastStack', 'setUnreadCount'
      ]);
      expect(recordedCalls[1].arguments, <String, Object?>{
        'messages': <Map<String, Object?>>[message.toJson()],
        'maxVisibleCount': 2,
        'channelName': 'general',
        'compact': true,
        'fontScale': 1.30,
      });
      expect(recordedCalls.last.arguments, 3);
      await tapped;
      expect(await dismissed, 'm1');

      final dismissedMap = controller.onToastDismissed.first;
      await simulateNativeCall(
        'onToastDismissed',
        <String, Object?>{'messageId': 'm2'},
      );
      expect(await dismissedMap, 'm2');

      await controller.setUnreadCount(-4);
      expect(recordedCalls.last.method, 'setUnreadCount');
      expect(recordedCalls.last.arguments, 0);

      await controller.showCollapsedOrb();
      expect(controller.keepsBackgroundStreamWhenPaused, isTrue);
      await simulateNativeCall('onLockOrSleep');
      expect(controller.keepsBackgroundStreamWhenPaused, isFalse);

      recordedCalls.clear();
      await controller.setOrbSize(68.0);
      expect(controller.orbSize, 68.0);
      await controller.setOrbSize(200.0);
      expect(controller.orbSize, 80.0);
      await controller.setToastFontScale(0.85);
      expect(controller.toastFontScale, 0.85);
      await controller.setToastFontScale(5.0);
      expect(controller.toastFontScale, 1.30);

      expect(recordedCalls.map((call) => call.method), <String>[
        'setOrbSize',
        'setOrbSize',
        'setToastFontScale',
        'setToastFontScale',
      ]);
      expect(recordedCalls[0].arguments, <String, Object?>{'size': 68.0});
      expect(recordedCalls[1].arguments, <String, Object?>{'size': 80.0});
      expect(recordedCalls[2].arguments, <String, Object?>{'scale': 0.85});
      expect(recordedCalls[3].arguments, <String, Object?>{'scale': 1.30});
    });

    test('rejects non-positive or non-finite expandPanel sizes', () async {
      final controller = AndroidOrbWindowController();
      addTearDown(controller.dispose);

      expect(
        () => controller.expandPanel(const Size(0, 300)),
        throwsArgumentError,
      );
      expect(
        () => controller.expandPanel(const Size(300, -10)),
        throwsArgumentError,
      );
      expect(
        () => controller.expandPanel(const Size(double.infinity, 300)),
        throwsArgumentError,
      );
      expect(recordedCalls, isEmpty);
    });

    test('emits onLockOrSleep and onPanelDismissRequested on broadcast streams',
        () async {
      final controller = AndroidOrbWindowController();
      addTearDown(controller.dispose);

      var lockCountA = 0;
      var lockCountB = 0;
      var dismissCount = 0;

      final subA = controller.onLockOrSleep.listen((_) => lockCountA++);
      final subB = controller.onLockOrSleep.listen((_) => lockCountB++);
      final subDismiss =
          controller.onPanelDismissRequested.listen((_) => dismissCount++);
      addTearDown(() async {
        await subA.cancel();
        await subB.cancel();
        await subDismiss.cancel();
      });

      final lockResponse = await simulateNativeCall('onLockOrSleep');
      final dismissResponse =
          await simulateNativeCall('onPanelDismissRequested');

      expect(codec.decodeEnvelope(lockResponse!), isNull);
      expect(codec.decodeEnvelope(dismissResponse!), isNull);
      expect(lockCountA, 1);
      expect(lockCountB, 1);
      expect(dismissCount, 1);
    });

    test('dispose clears MethodChannel handler and closes event streams',
        () async {
      final controller = AndroidOrbWindowController();

      var lockDone = false;
      var dismissDone = false;
      final subLock =
          controller.onLockOrSleep.listen((_) {}, onDone: () => lockDone = true);
      final subDismiss = controller.onPanelDismissRequested
          .listen((_) {}, onDone: () => dismissDone = true);

      await controller.dispose();
      // Calling dispose twice is a safe no-op.
      await controller.dispose();

      expect(lockDone, isTrue);
      expect(dismissDone, isTrue);

      final responseAfterDispose = await simulateNativeCall('onLockOrSleep');
      expect(responseAfterDispose, isNull);

      await subLock.cancel();
      await subDismiss.cancel();
    });

    test(
      'forwards notification permission, battery optimization, and app details settings calls',
      () async {
        final controller = AndroidOrbWindowController();
        addTearDown(controller.dispose);

        mockNotificationPermission = false;
        expect(await controller.hasNotificationPermission(), isFalse);
        mockNotificationPermission = true;
        expect(await controller.hasNotificationPermission(), isTrue);

        mockRequestNotificationPermissionResult = false;
        expect(await controller.requestNotificationPermission(), isFalse);
        mockRequestNotificationPermissionResult = true;
        expect(await controller.requestNotificationPermission(), isTrue);

        mockIgnoringBatteryOptimizations = false;
        expect(await controller.isIgnoringBatteryOptimizations(), isFalse);
        mockIgnoringBatteryOptimizations = true;
        expect(await controller.isIgnoringBatteryOptimizations(), isTrue);

        returnNullAndroidPermissionBool = true;
        expect(await controller.hasNotificationPermission(), isFalse);
        expect(await controller.requestNotificationPermission(), isFalse);
        expect(await controller.isIgnoringBatteryOptimizations(), isFalse);

        await controller.openBatteryOptimizationSettings();
        await controller.openAppDetailsSettings();

        expect(
          recordedCalls.map((MethodCall c) => c.method).toList(),
          <String>[
            'hasNotificationPermission',
            'hasNotificationPermission',
            'requestNotificationPermission',
            'requestNotificationPermission',
            'isIgnoringBatteryOptimizations',
            'isIgnoringBatteryOptimizations',
            'hasNotificationPermission',
            'requestNotificationPermission',
            'isIgnoringBatteryOptimizations',
            'openBatteryOptimizationSettings',
            'openAppDetailsSettings',
          ],
        );
      },
    );
  });
}
