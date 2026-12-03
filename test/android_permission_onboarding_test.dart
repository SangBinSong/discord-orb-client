import 'dart:convert';

import 'package:discord_orb/app.dart';
import 'package:discord_orb/contracts/auth_repository.dart';
import 'package:discord_orb/contracts/orb_window_controller.dart';
import 'package:discord_orb/core/device_identity_store.dart';
import 'package:discord_orb/core/http_client.dart';
import 'package:discord_orb/models/message_models.dart';
import 'package:discord_orb/models/session_models.dart';
import 'package:discord_orb/ui/settings/session_settings_sheet.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

class _ConfigurableAndroidWindowController extends NoopOrbWindowController {
  bool overlayGranted = true;
  bool notificationsGranted = true;
  bool nextNotificationRequestResult = true;
  bool ignoringBatteryOptimizations = false;

  int hasOverlayPermissionCalls = 0;
  int openOverlaySettingsCalls = 0;
  int hasNotificationPermissionCalls = 0;
  int requestNotificationPermissionCalls = 0;
  int isIgnoringBatteryOptimizationsCalls = 0;
  int openBatterySettingsCalls = 0;
  int openAppDetailsSettingsCalls = 0;
  int showCollapsedOrbCalls = 0;

  final List<String> callLog = <String>[];

  @override
  Future<bool> hasOverlayPermission() async {
    hasOverlayPermissionCalls++;
    return overlayGranted;
  }

  @override
  Future<void> openOverlayPermissionSettings() async {
    openOverlaySettingsCalls++;
    callLog.add('openOverlayPermissionSettings');
  }

  @override
  Future<bool> hasNotificationPermission() async {
    hasNotificationPermissionCalls++;
    return notificationsGranted;
  }

  @override
  Future<bool> requestNotificationPermission() async {
    requestNotificationPermissionCalls++;
    callLog.add('requestNotificationPermission');
    notificationsGranted = nextNotificationRequestResult;
    return notificationsGranted;
  }

  @override
  Future<bool> isIgnoringBatteryOptimizations() async {
    isIgnoringBatteryOptimizationsCalls++;
    return ignoringBatteryOptimizations;
  }

  @override
  Future<void> openBatteryOptimizationSettings() async {
    openBatterySettingsCalls++;
    callLog.add('openBatteryOptimizationSettings');
  }

  @override
  Future<void> openAppDetailsSettings() async {
    openAppDetailsSettingsCalls++;
    callLog.add('openAppDetailsSettings');
  }

  @override
  Future<void> showCollapsedOrb() async {
    showCollapsedOrbCalls++;
    callLog.add('showCollapsedOrb');
  }

  @override
  Future<void> setPanelPinned(bool pinned) async {
    await super.setPanelPinned(pinned);
    callLog.add('setPanelPinned:$pinned');
  }

  @override
  Future<void> setToastNotificationsEnabled(bool enabled) async {
    await super.setToastNotificationsEnabled(enabled);
    callLog.add('setToastNotificationsEnabled:$enabled');
  }

  @override
  Future<void> setToastLayout(ChatListLayout layout) async {
    await super.setToastLayout(layout);
    callLog.add('setToastLayout:${layout.name}');
  }

  @override
  Future<void> setOrbSize(double size) async {
    await super.setOrbSize(size);
    callLog.add('setOrbSize:${DeviceIdentityStore.clampOrbSize(size)}');
  }

  @override
  Future<void> setToastFontScale(double scale) async {
    await super.setToastFontScale(scale);
    callLog.add(
      'setToastFontScale:${DeviceIdentityStore.clampToastFontScale(scale)}',
    );
  }
}

Future<InMemorySecureKeyValueStore> _seedSignedInOrbStore({
  required OrbPlatform platform,
  bool customPreferences = false,
}) async {
  final store = InMemorySecureKeyValueStore();
  final identityStore = DeviceIdentityStore(
    store: store,
    defaultPlatform: platform,
  );
  await identityStore.configureBackend('https://orb.example.com');
  await identityStore.saveSelectedChannel(
    jsonEncode(<String, dynamic>{
      'guild_id': 'g-1',
      'guild_name': 'Orb Guild',
      'channel_id': 'ch-1',
      'channel_name': 'general',
    }),
  );
  final now = DateTime.now().toUtc();
  await identityStore.saveSessionTokens(
    'https://orb.example.com',
    OrbSessionTokens(
      accessToken: 'synthetic-access',
      refreshToken: 'synthetic-refresh',
      accessExpiresAt: now.add(const Duration(minutes: 15)),
      sessionExpiresAt: now.add(const Duration(days: 30)),
    ),
  );
  if (customPreferences) {
    await identityStore.savePanelPinned(false);
    await identityStore.saveToastNotificationsEnabled(false);
    await identityStore.saveToastLayout(ChatListLayout.compact);
    await identityStore.saveOrbSize(68.0);
    await identityStore.saveToastFontScale(1.15);
  }
  return store;
}

OrbHttpClient _createStubHttpClient() {
  return OrbHttpClient(
    inner: MockClient((http.Request request) async {
      return http.Response(
        jsonEncode(<String, dynamic>{
          'guild_id': 'g-1',
          'channel_id': 'ch-1',
          'messages': <dynamic>[],
        }),
        200,
        headers: const <String, String>{'content-type': 'application/json'},
      );
    }),
  );
}

Future<void> _pumpSettled(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 200));
  await tester.pump(const Duration(milliseconds: 100));
}

void main() {
  testWidgets(
    'Android shows overlay onboarding when denied, auto-activates & syncs on resumed, and re-shows on revocation',
    (WidgetTester tester) async {
      final store = await _seedSignedInOrbStore(
        platform: OrbPlatform.android,
        customPreferences: true,
      );
      final httpClient = _createStubHttpClient();
      addTearDown(httpClient.close);

      final windowController = _ConfigurableAndroidWindowController()
        ..overlayGranted = false
        ..notificationsGranted = false
        ..ignoringBatteryOptimizations = false;
      addTearDown(windowController.dispose);

      await tester.pumpWidget(
        DiscordOrbApp(
          platform: OrbPlatform.android,
          secureStore: store,
          httpClient: httpClient,
          windowController: windowController,
        ),
      );
      await _pumpSettled(tester);

      // Onboarding card with Restricted Settings guide is visible, overlay is NOT started.
      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsOneWidget,
      );
      expect(find.textContaining('다른 앱 위에 표시 권한'), findsWidgets);
      expect(find.textContaining('제한된 설정'), findsWidgets);
      expect(find.text('Open Overlay Settings'), findsOneWidget);
      expect(find.text('Open App Info'), findsOneWidget);
      expect(windowController.showCollapsedOrbCalls, 0);

      // Tapping buttons opens respective system settings.
      await tester.tap(
        find.byKey(DiscordOrbApp.openOverlaySettingsButtonKey),
      );
      await tester.tap(find.byKey(DiscordOrbApp.openAppInfoButtonKey));
      await tester.pump();
      expect(windowController.openOverlaySettingsCalls, 1);
      expect(windowController.openAppDetailsSettingsCalls, 1);

      // User grants overlay permission and returns to the app (resumed).
      windowController.callLog.clear();
      windowController.overlayGranted = true;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await _pumpSettled(tester);

      // Onboarding card closes and overlay auto-activates with synced preferences.
      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsNothing,
      );
      expect(windowController.showCollapsedOrbCalls, 1);
      final showIndex = windowController.callLog.indexOf('showCollapsedOrb');
      expect(showIndex, greaterThan(0));
      final beforeShow = windowController.callLog.sublist(0, showIndex);
      expect(
        beforeShow,
        containsAll(<String>[
          'setPanelPinned:false',
          'setToastNotificationsEnabled:false',
          'setToastLayout:compact',
          'setOrbSize:68.0',
          'setToastFontScale:1.15',
        ]),
      );

      // Another resume while permission remains granted does not re-trigger showCollapsedOrb.
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await _pumpSettled(tester);
      expect(windowController.showCollapsedOrbCalls, 1);

      // Revoking overlay permission and returning re-displays onboarding card.
      windowController.overlayGranted = false;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await _pumpSettled(tester);
      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsOneWidget,
      );
      expect(windowController.showCollapsedOrbCalls, 1);

      // Re-granting permission and returning activates overlay again.
      windowController.overlayGranted = true;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await _pumpSettled(tester);
      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsNothing,
      );
      expect(windowController.showCollapsedOrbCalls, 2);
    },
  );

  testWidgets(
    'Android notification denial does not block overlay and SessionSettingsSheet live-updates statuses',
    (WidgetTester tester) async {
      final store = await _seedSignedInOrbStore(platform: OrbPlatform.android);
      final httpClient = _createStubHttpClient();
      addTearDown(httpClient.close);

      final windowController = _ConfigurableAndroidWindowController()
        ..overlayGranted = true
        ..notificationsGranted = false
        ..nextNotificationRequestResult = false
        ..ignoringBatteryOptimizations = false;
      addTearDown(windowController.dispose);

      await tester.pumpWidget(
        DiscordOrbApp(
          platform: OrbPlatform.android,
          secureStore: store,
          httpClient: httpClient,
          windowController: windowController,
        ),
      );
      await _pumpSettled(tester);

      // Overlay starts even when POST_NOTIFICATIONS is denied.
      expect(windowController.showCollapsedOrbCalls, 1);
      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsNothing,
      );

      // Open SessionSettingsSheet and verify Android permissions section.
      await tester.tap(find.byKey(DiscordOrbApp.openSettingsButtonKey));
      await _pumpSettled(tester);

      expect(
        find.byKey(SessionSettingsSheet.androidPermissionsSectionKey),
        findsOneWidget,
      );
      expect(find.text('Denied'), findsOneWidget);
      expect(find.text('Optimized'), findsOneWidget);

      // Request notification permission -> denied does not crash or block overlay.
      await tester.ensureVisible(
        find.byKey(SessionSettingsSheet.notificationPermissionButtonKey),
      );
      await tester.tap(
        find.byKey(SessionSettingsSheet.notificationPermissionButtonKey),
      );
      await _pumpSettled(tester);
      expect(windowController.requestNotificationPermissionCalls, 1);
      expect(find.text('Denied'), findsOneWidget);

      // Battery Settings & App Info buttons invoke respective native intents.
      await tester.ensureVisible(
        find.byKey(SessionSettingsSheet.batterySettingsButtonKey),
      );
      await tester.tap(
        find.byKey(SessionSettingsSheet.batterySettingsButtonKey),
      );
      await tester.ensureVisible(
        find.byKey(SessionSettingsSheet.appInfoButtonKey),
      );
      await tester.tap(find.byKey(SessionSettingsSheet.appInfoButtonKey));
      await tester.pump();
      expect(windowController.openBatterySettingsCalls, 1);
      expect(windowController.openAppDetailsSettingsCalls, 1);

      // Grant notification permission and unrestricted battery -> sheet live-updates.
      windowController.nextNotificationRequestResult = true;
      await tester.tap(
        find.byKey(SessionSettingsSheet.notificationPermissionButtonKey),
      );
      await _pumpSettled(tester);
      expect(windowController.requestNotificationPermissionCalls, 2);
      expect(find.text('Denied'), findsNothing);

      windowController.ignoringBatteryOptimizations = true;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await _pumpSettled(tester);
      expect(find.text('Unrestricted'), findsOneWidget);
    },
  );

  testWidgets(
    'Desktop never renders Android onboarding card or Android permissions section',
    (WidgetTester tester) async {
      final store = await _seedSignedInOrbStore(platform: OrbPlatform.macos);
      final httpClient = _createStubHttpClient();
      addTearDown(httpClient.close);

      final windowController = _ConfigurableAndroidWindowController()
        ..overlayGranted = false
        ..notificationsGranted = false
        ..ignoringBatteryOptimizations = false;
      addTearDown(windowController.dispose);

      await tester.pumpWidget(
        DiscordOrbApp(
          platform: OrbPlatform.macos,
          secureStore: store,
          httpClient: httpClient,
          windowController: windowController,
        ),
      );
      await _pumpSettled(tester);

      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsNothing,
      );

      await tester.tap(find.byKey(DiscordOrbApp.openSettingsButtonKey));
      await _pumpSettled(tester);
      expect(
        find.byKey(SessionSettingsSheet.androidPermissionsSectionKey),
        findsNothing,
      );
      expect(
        find.byKey(SessionSettingsSheet.batterySettingsButtonKey),
        findsNothing,
      );
      expect(
        find.byKey(SessionSettingsSheet.appInfoButtonKey),
        findsNothing,
      );
    },
  );

  testWidgets(
    'Android channel selection enters onboarding when overlay permission is denied and activates on resumed',
    (WidgetTester tester) async {
      final store = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: store,
        defaultPlatform: OrbPlatform.android,
      );
      await identityStore.configureBackend('https://orb.example.com');
      final now = DateTime.now().toUtc();
      await identityStore.saveSessionTokens(
        'https://orb.example.com',
        OrbSessionTokens(
          accessToken: 'synthetic-access',
          refreshToken: 'synthetic-refresh',
          accessExpiresAt: now.add(const Duration(minutes: 15)),
          sessionExpiresAt: now.add(const Duration(days: 30)),
        ),
      );

      final httpClient = OrbHttpClient(
        inner: MockClient((http.Request request) async {
          if (request.url.path == '/api/v1/channels') {
            return http.Response(
              jsonEncode(<String, dynamic>{
                'guilds': <Map<String, dynamic>>[
                  <String, dynamic>{
                    'guild_id': 'g-1',
                    'guild_name': 'Orb Guild',
                    'channels': <Map<String, dynamic>>[
                      <String, dynamic>{
                        'guild_id': 'g-1',
                        'guild_name': 'Orb Guild',
                        'channel_id': 'ch-1',
                        'channel_name': 'general',
                      },
                    ],
                  },
                ],
              }),
              200,
              headers: const <String, String>{
                'content-type': 'application/json',
              },
            );
          }
          return http.Response(
            jsonEncode(<String, dynamic>{
              'guild_id': 'g-1',
              'channel_id': 'ch-1',
              'messages': <dynamic>[],
            }),
            200,
            headers: const <String, String>{'content-type': 'application/json'},
          );
        }),
      );
      addTearDown(httpClient.close);

      final windowController = _ConfigurableAndroidWindowController()
        ..overlayGranted = false
        ..notificationsGranted = false
        ..ignoringBatteryOptimizations = false;
      addTearDown(windowController.dispose);

      await tester.pumpWidget(
        DiscordOrbApp(
          platform: OrbPlatform.android,
          secureStore: store,
          httpClient: httpClient,
          windowController: windowController,
        ),
      );
      await _pumpSettled(tester);

      expect(find.text('Select Channel'), findsOneWidget);
      await tester.tap(find.byKey(const Key('channel_tile_ch-1')));
      await _pumpSettled(tester);

      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsOneWidget,
      );
      expect(windowController.showCollapsedOrbCalls, 0);

      // Tapping onboarding Allow Notifications & Battery Settings buttons works safely.
      windowController.nextNotificationRequestResult = false;
      await tester.ensureVisible(
        find.byKey(DiscordOrbApp.onboardingNotificationButtonKey),
      );
      await tester.tap(
        find.byKey(DiscordOrbApp.onboardingNotificationButtonKey),
      );
      await tester.ensureVisible(
        find.byKey(DiscordOrbApp.onboardingBatterySettingsButtonKey),
      );
      await tester.tap(
        find.byKey(DiscordOrbApp.onboardingBatterySettingsButtonKey),
      );
      await _pumpSettled(tester);
      expect(windowController.requestNotificationPermissionCalls, 1);
      expect(windowController.openBatterySettingsCalls, 1);

      windowController.overlayGranted = true;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await _pumpSettled(tester);
      expect(
        find.byKey(DiscordOrbApp.overlayPermissionCardKey),
        findsNothing,
      );
      expect(windowController.showCollapsedOrbCalls, 1);
    },
  );
}
