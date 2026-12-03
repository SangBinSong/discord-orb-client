import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:discord_orb/api/preview_repository_impl.dart';
import 'package:discord_orb/api/sse_parser.dart';
import 'package:discord_orb/app.dart';
import 'package:discord_orb/auth/auth_repository_impl.dart';
import 'package:discord_orb/auth/oauth_loopback_listener.dart';
import 'package:discord_orb/auth/oauth_scheme_listener.dart';
import 'package:discord_orb/auth/pkce.dart';
import 'package:discord_orb/auth/token_manager.dart';
import 'package:discord_orb/contracts/auth_repository.dart';
import 'package:discord_orb/core/device_identity_store.dart';
import 'package:discord_orb/core/http_client.dart';
import 'package:discord_orb/core/https_validator.dart';
import 'package:discord_orb/models/message_models.dart';
import 'package:discord_orb/models/orb_error.dart';
import 'package:discord_orb/models/session_models.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

class _RecordingBrowserLauncher implements SystemBrowserLauncher {
  final List<Uri> launchedUris = <Uri>[];
  Future<void> Function(Uri uri)? onLaunch;

  @override
  Future<void> launch(Uri uri) async {
    launchedUris.add(uri);
    final callback = onLaunch;
    if (callback != null) {
      await callback(uri);
    }
  }
}

class _RealHttpOverrides extends HttpOverrides {}

Future<void> _withRealLoopbackHttpClient(
  Future<void> Function(HttpClient client) action,
) {
  return HttpOverrides.runWithHttpOverrides(
    () async {
      final client = HttpClient();
      try {
        await action(client);
      } finally {
        client.close(force: true);
      }
    },
    _RealHttpOverrides(),
  );
}

OrbSessionTokens _makeTokens({
  String accessToken = 'synthetic-access-1',
  String refreshToken = 'synthetic-refresh-1',
  Duration accessTtl = const Duration(minutes: 15),
  Duration sessionTtl = const Duration(days: 30),
  DateTime? now,
}) {
  final base = (now ?? DateTime.utc(2026, 11, 19, 12, 0)).toUtc();
  return OrbSessionTokens(
    accessToken: accessToken,
    refreshToken: refreshToken,
    accessExpiresAt: base.add(accessTtl),
    sessionExpiresAt: base.add(sessionTtl),
  );
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('HttpsValidator', () {
    test('accepts and normalizes valid https backend URLs', () {
      final normalized = HttpsValidator.validateBackendBaseUrl(
        '  https://Orb.Example.COM:8443/api/  ',
      );
      expect(normalized.toString(), 'https://orb.example.com:8443/api');

      final endpoint = HttpsValidator.resolveEndpoint(
        normalized.toString(),
        '/healthz',
      );
      expect(endpoint.toString(), 'https://orb.example.com:8443/api/healthz');
    });

    test('rejects http, other schemes, userinfo, missing host, and 127.0.0.1',
        () {
      final rejected = <String>[
        '',
        'http://orb.example.com',
        'ftp://orb.example.com',
        'discordorb://auth/callback',
        'https://',
        'https://user:pass@orb.example.com',
        'https://user@orb.example.com',
        'https://127.0.0.1:8443',
        'http://127.0.0.1:8080',
        'https://[::1]:8443',
        'https://orb.example.com?foo=bar',
        'https://orb.example.com#frag',
      ];

      for (final raw in rejected) {
        expect(
          () => HttpsValidator.validateBackendBaseUrl(raw),
          throwsA(
            isA<OrbException>().having(
              (e) => e.state,
              'state',
              OrbPreviewState.networkError,
            ),
          ),
          reason: 'Expected "$raw" to be rejected',
        );
      }
    });

    test('validateRedirectUri blocks http downgrade and invalid targets', () {
      final current = Uri.parse('https://orb.example.com/api/v1/channels');

      expect(
        () => HttpsValidator.validateRedirectUri(
          current,
          'http://orb.example.com/api/v1/channels',
        ),
        throwsA(
          isA<OrbException>().having(
            (e) => e.code,
            'code',
            'https_downgrade_redirect',
          ),
        ),
      );

      expect(
        () => HttpsValidator.validateRedirectUri(
          current,
          'https://user:secret@orb.example.com/next',
        ),
        throwsA(
          isA<OrbException>().having(
            (e) => e.code,
            'code',
            'userinfo_not_allowed',
          ),
        ),
      );

      expect(
        HttpsValidator.validateRedirectUri(current, '/v2/channels').toString(),
        'https://orb.example.com/v2/channels',
      );
    });
  });

  group('OrbHttpClient', () {
    test('blocks plaintext http:// before touching inner client', () async {
      var calls = 0;
      final mockInner = MockClient((request) async {
        calls++;
        return http.Response('ok', 200);
      });
      final client = OrbHttpClient(inner: mockInner);
      addTearDown(client.close);

      await expectLater(
        client.get(Uri.parse('http://orb.example.com/healthz')),
        throwsA(
          isA<OrbException>().having(
            (e) => e.code,
            'code',
            'insecure_http_scheme',
          ),
        ),
      );
      expect(calls, 0);
    });

    test('disables followRedirects and blocks http downgrade without sending credentials',
        () async {
      final requestedUris = <Uri>[];
      final followRedirectFlags = <bool>[];
      final mockInner = MockClient((request) async {
        requestedUris.add(request.url);
        followRedirectFlags.add(request.followRedirects);
        return http.Response(
          '',
          302,
          headers: <String, String>{
            'location': 'http://downgraded.example.com/steal',
          },
        );
      });

      final client = OrbHttpClient(inner: mockInner);
      addTearDown(client.close);

      await expectLater(
        client.get(
          Uri.parse('https://orb.example.com/api/v1/channels'),
          headers: const <String, String>{
            'authorization': 'Bearer synthetic-secret-token',
          },
        ),
        throwsA(
          isA<OrbException>().having(
            (e) => e.code,
            'code',
            'https_downgrade_redirect',
          ),
        ),
      );

      expect(followRedirectFlags, <bool>[false]);
      expect(requestedUris, <Uri>[
        Uri.parse('https://orb.example.com/api/v1/channels'),
      ]);
    });

    test('strips sensitive headers on cross-origin https redirects and keeps same-origin',
        () async {
      final capturedHeaders = <Map<String, String>>[];
      final mockInner = MockClient((request) async {
        capturedHeaders.add(Map<String, String>.from(request.headers));
        if (request.url.host == 'orb.example.com' &&
            request.url.path == '/step1') {
          return http.Response(
            '',
            302,
            headers: const <String, String>{'location': '/step2'},
          );
        }
        if (request.url.host == 'orb.example.com' &&
            request.url.path == '/step2') {
          return http.Response(
            '',
            302,
            headers: const <String, String>{
              'location': 'https://cdn.other.example/final',
            },
          );
        }
        return http.Response('{"ok":true}', 200);
      });

      final client = OrbHttpClient(inner: mockInner);
      addTearDown(client.close);

      final response = await client.get(
        Uri.parse('https://orb.example.com/step1'),
        headers: const <String, String>{
          'authorization': 'Bearer synthetic-token',
          'cookie': 'session=abc',
        },
      );

      expect(response.statusCode, 200);
      expect(capturedHeaders, hasLength(3));
      expect(capturedHeaders[0]['authorization'], 'Bearer synthetic-token');
      expect(capturedHeaders[1]['authorization'], 'Bearer synthetic-token');
      expect(capturedHeaders[2].containsKey('authorization'), isFalse);
      expect(capturedHeaders[2].containsKey('cookie'), isFalse);
    });

    test('strict IoHttpClient configures badCertificateCallback and surfaces TLS failures',
        () async {
      final ioClient = OrbHttpClient.createStrictIoHttpClient();
      addTearDown(ioClient.close);
      expect(ioClient, isA<HttpClient>());

      final tlsFailingClient = OrbHttpClient(
        inner: MockClient((_) async {
          throw const HandshakeException('Certificate verify failed');
        }),
      );
      addTearDown(tlsFailingClient.close);

      await expectLater(
        tlsFailingClient.get(Uri.parse('https://orb.example.com/healthz')),
        throwsA(
          isA<OrbException>()
              .having((e) => e.code, 'code', 'tls_handshake_failed')
              .having((e) => e.state, 'state', OrbPreviewState.networkError),
        ),
      );
    });
  });

  group('DeviceIdentityStore', () {
    test('binds random device_id per backend and wipes old state on backend change',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
        defaultDeviceName: 'Test Mac',
      );

      final idA1 = await identityStore.configureBackend('https://a.example.com/');
      final idA2 = await identityStore.configureBackend('https://a.example.com');
      expect(idA1.deviceId, isNotEmpty);
      expect(idA2.deviceId, idA1.deviceId);
      expect(idA1.deviceName, 'Test Mac');
      expect(idA1.platform, OrbPlatform.macos);

      final tokensA = _makeTokens(accessToken: 'synthetic-a-access');
      await identityStore.saveSessionTokens('https://a.example.com', tokensA);
      await identityStore.saveSelectedChannel('g1:c1');
      expect(
        await identityStore.readSessionTokens('https://a.example.com'),
        tokensA,
      );
      expect(await identityStore.readSelectedChannel(), 'g1:c1');

      // Switch to backend B: old tokens, selected channel, and memory wiped.
      final idB = await identityStore.configureBackend('https://b.example.com');
      expect(idB.deviceId, isNotEmpty);
      expect(idB.deviceId, isNot(idA1.deviceId));
      expect(
        await identityStore.readSessionTokens('https://a.example.com'),
        isNull,
      );
      expect(await identityStore.readSelectedChannel(), isNull);
      expect(await kvStore.read(DeviceIdentityStore.selectedChannelKey), isNull);
      expect(identityStore.cachedTokens, isNull);
      expect(identityStore.cachedSelectedChannel, isNull);
      expect(
        await identityStore.readActiveBackendUrl(),
        'https://b.example.com',
      );
    });

    test('generateDeviceId uses Random.secure UUID v4 format', () {
      final kvStore = InMemorySecureKeyValueStore();
      final store = DeviceIdentityStore(
        store: kvStore,
        random: Random.secure(),
      );

      final first = store.generateDeviceId();
      final second = store.generateDeviceId();
      final uuidV4Pattern = RegExp(
        r'^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$',
      );
      expect(uuidV4Pattern.hasMatch(first), isTrue);
      expect(uuidV4Pattern.hasMatch(second), isTrue);
      expect(first, isNot(second));
    });

    test('persists panelPinned and toastNotificationsEnabled with true defaults',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final store = DeviceIdentityStore(store: kvStore);

      expect(await store.readPanelPinned(), isTrue);
      expect(await store.readToastNotificationsEnabled(), isTrue);

      await store.savePanelPinned(false);
      await store.saveToastNotificationsEnabled(false);
      expect(await store.readPanelPinned(), isFalse);
      expect(await store.readToastNotificationsEnabled(), isFalse);
      expect(await kvStore.read(DeviceIdentityStore.panelPinnedKey), 'false');
      expect(
        await kvStore.read(DeviceIdentityStore.toastNotificationsEnabledKey),
        'false',
      );

      await store.savePanelPinned(true);
      await store.saveToastNotificationsEnabled(true);
      expect(await store.readPanelPinned(), isTrue);
      expect(await store.readToastNotificationsEnabled(), isTrue);
    });

    test('persists and clamps maxVisibleToastCount within 1..5 defaulting to 3',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final store = DeviceIdentityStore(store: kvStore);

      expect(await store.readMaxVisibleToastCount(), 3);

      await store.saveMaxVisibleToastCount(5);
      expect(await store.readMaxVisibleToastCount(), 5);
      expect(
        await kvStore.read(DeviceIdentityStore.maxVisibleToastCountKey),
        '5',
      );

      await store.saveMaxVisibleToastCount(0);
      expect(await store.readMaxVisibleToastCount(), 1);

      await store.saveMaxVisibleToastCount(99);
      expect(await store.readMaxVisibleToastCount(), 5);

      await kvStore.write(DeviceIdentityStore.maxVisibleToastCountKey, 'bad');
      expect(await store.readMaxVisibleToastCount(), 3);
    });

    test('persists toastLayout defaulting to standard', () async {
      final kvStore = InMemorySecureKeyValueStore();
      final store = DeviceIdentityStore(store: kvStore);

      expect(await store.readToastLayout(), ChatListLayout.standard);

      await store.saveToastLayout(ChatListLayout.compact);
      expect(await store.readToastLayout(), ChatListLayout.compact);
      expect(
        await kvStore.read(DeviceIdentityStore.toastLayoutKey),
        'compact',
      );

      await store.saveToastLayout(ChatListLayout.standard);
      expect(await store.readToastLayout(), ChatListLayout.standard);
      expect(
        await kvStore.read(DeviceIdentityStore.toastLayoutKey),
        'standard',
      );

      await kvStore.write(DeviceIdentityStore.toastLayoutKey, 'invalid');
      expect(await store.readToastLayout(), ChatListLayout.standard);
    });

    test('persists and clamps orbSize within 44..80 defaulting to 56', () async {
      final kvStore = InMemorySecureKeyValueStore();
      final store = DeviceIdentityStore(store: kvStore);

      expect(await store.readOrbSize(), 56.0);
      expect(OrbSizePreset.small.diameter, 44.0);
      expect(OrbSizePreset.medium.diameter, 56.0);
      expect(OrbSizePreset.large.diameter, 68.0);
      expect(OrbSizePreset.extraLarge.diameter, 80.0);

      await store.saveOrbSize(OrbSizePreset.extraLarge.diameter);
      expect(await store.readOrbSize(), 80.0);
      expect(await kvStore.read(DeviceIdentityStore.orbSizeKey), '80.0');

      await store.saveOrbSize(12.0);
      expect(await store.readOrbSize(), 44.0);

      await store.saveOrbSize(200.0);
      expect(await store.readOrbSize(), 80.0);

      expect(DeviceIdentityStore.clampOrbSize(double.nan), 56.0);
      expect(DeviceIdentityStore.clampOrbSize(double.infinity), 56.0);

      await kvStore.write(DeviceIdentityStore.orbSizeKey, 'large');
      expect(await store.readOrbSize(), 68.0);

      await kvStore.write(DeviceIdentityStore.orbSizeKey, 'bad');
      expect(await store.readOrbSize(), 56.0);
    });

    test('persists and clamps toastFontScale within 0.85..1.30 defaulting to 1.0',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final store = DeviceIdentityStore(store: kvStore);

      expect(await store.readToastFontScale(), 1.0);
      expect(ToastFontScalePreset.small.scale, 0.85);
      expect(ToastFontScalePreset.medium.scale, 1.0);
      expect(ToastFontScalePreset.large.scale, 1.15);
      expect(ToastFontScalePreset.extraLarge.scale, 1.30);

      await store.saveToastFontScale(ToastFontScalePreset.extraLarge.scale);
      expect(await store.readToastFontScale(), 1.30);
      expect(
        await kvStore.read(DeviceIdentityStore.toastFontScaleKey),
        '1.3',
      );

      await store.saveToastFontScale(0.2);
      expect(await store.readToastFontScale(), 0.85);

      await store.saveToastFontScale(3.5);
      expect(await store.readToastFontScale(), 1.30);

      expect(DeviceIdentityStore.clampToastFontScale(double.nan), 1.0);
      expect(DeviceIdentityStore.clampToastFontScale(double.infinity), 1.0);

      await kvStore.write(DeviceIdentityStore.toastFontScaleKey, 'small');
      expect(await store.readToastFontScale(), 0.85);

      await kvStore.write(DeviceIdentityStore.toastFontScaleKey, 'bad');
      expect(await store.readToastFontScale(), 1.0);
    });
  });

  group('PkcePair', () {
    test('computes RFC 7636 S256 challenge without padding', () {
      const rfcVerifier = 'dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk';
      const rfcExpectedChallenge =
          'E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM';

      expect(PkcePair.computeS256Challenge(rfcVerifier), rfcExpectedChallenge);

      final generated = PkcePair.generate();
      expect(generated.codeChallengeMethod, 'S256');
      expect(generated.codeVerifier.length, inInclusiveRange(43, 128));
      expect(generated.codeVerifier.contains('='), isFalse);
      expect(generated.codeChallenge.contains('='), isFalse);
      expect(generated.state.contains('='), isFalse);
      expect(
        PkcePair.computeS256Challenge(generated.codeVerifier),
        generated.codeChallenge,
      );
    });
  });

  group('OAuthLoopbackListener', () {
    test('receives ticket and state on 127.0.0.1 ephemeral port and closes',
        () async {
      final listener = OAuthLoopbackListener();
      final redirectUri = await listener.start();
      expect(redirectUri.scheme, 'http');
      expect(redirectUri.host, '127.0.0.1');
      expect(redirectUri.port, greaterThan(0));
      expect(redirectUri.path, '/callback');

      final resultFuture = listener.waitForCallback(
        expectedState: 'state-123',
        timeout: const Duration(seconds: 5),
      );

      await _withRealLoopbackHttpClient((rawHttp) async {
        // Unrelated paths like /favicon.ico should not abort the listener.
        final faviconReq = await rawHttp.getUrl(
          redirectUri.replace(path: '/favicon.ico'),
        );
        final faviconResp = await faviconReq.close();
        await faviconResp.drain<void>();
        expect(faviconResp.statusCode, HttpStatus.notFound);

        final cbReq = await rawHttp.getUrl(
          redirectUri.replace(
            queryParameters: const <String, String>{
              'ticket': 'synthetic-ticket-abc',
              'state': 'state-123',
            },
          ),
        );
        final cbResp = await cbReq.close();
        final body = await utf8.decoder.bind(cbResp).join();
        expect(cbResp.statusCode, HttpStatus.ok);
        expect(body, isNot(contains('synthetic-ticket-abc')));
      });

      final result = await resultFuture;
      expect(result.ticket, 'synthetic-ticket-abc');
      expect(result.state, 'state-123');
      expect(listener.redirectUri, isNull);
    });

    test('supports cancel and state mismatch rejection', () async {
      final cancelListener = OAuthLoopbackListener();
      await cancelListener.start();
      final waitCancel = cancelListener.waitForCallback();
      final cancelExpectation = expectLater(
        waitCancel,
        throwsA(
          isA<OrbException>().having((e) => e.code, 'code', 'oauth_cancelled'),
        ),
      );
      await cancelListener.cancel();
      await cancelExpectation;

      final mismatchListener = OAuthLoopbackListener();
      final uri = await mismatchListener.start();
      final waitMismatch = mismatchListener.waitForCallback(
        expectedState: 'expected-state',
      );
      final mismatchExpectation = expectLater(
        waitMismatch,
        throwsA(
          isA<OrbException>().having(
            (e) => e.code,
            'code',
            'oauth_state_mismatch',
          ),
        ),
      );

      await _withRealLoopbackHttpClient((rawHttp) async {
        final req = await rawHttp.getUrl(
          uri.replace(
            queryParameters: const <String, String>{
              'ticket': 'synthetic-ticket',
              'state': 'wrong-state',
            },
          ),
        );
        final resp = await req.close();
        await resp.drain<void>();
        expect(resp.statusCode, HttpStatus.badRequest);
      });

      await mismatchExpectation;
    });
  });

  group('OAuthSchemeListener', () {
    test('parses discordorb://auth/callback via MethodChannel getInitialLink & onLink',
        () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const channel = MethodChannel(OrbPlatformChannels.authLinks);

      // 1. Test getInitialLink delivery
      messenger.setMockMethodCallHandler(channel, (MethodCall call) async {
        if (call.method == 'getInitialLink') {
          return 'discordorb://auth/callback?ticket=synthetic-init&state=st-1';
        }
        return null;
      });

      final initialListener = OAuthSchemeListener(channel: channel);
      addTearDown(initialListener.dispose);

      final initialResult = await initialListener.waitForCallback(
        expectedState: 'st-1',
        timeout: const Duration(seconds: 2),
      );
      expect(initialResult.ticket, 'synthetic-init');
      expect(initialResult.state, 'st-1');

      // 2. Test onLink delivery from native platform
      messenger.setMockMethodCallHandler(channel, (MethodCall call) async {
        if (call.method == 'getInitialLink') return null;
        return null;
      });

      final streamListener = OAuthSchemeListener(channel: channel);
      addTearDown(streamListener.dispose);

      final pending = streamListener.waitForCallback(
        expectedState: 'st-2',
        timeout: const Duration(seconds: 2),
      );

      await Future<void>.delayed(Duration.zero);
      await messenger.handlePlatformMessage(
        OrbPlatformChannels.authLinks,
        const StandardMethodCodec().encodeMethodCall(
          const MethodCall(
            'onLink',
            'discordorb://auth/callback?ticket=synthetic-live&state=st-2',
          ),
        ),
        (_) {},
      );

      final liveResult = await pending;
      expect(liveResult.ticket, 'synthetic-live');
      expect(liveResult.state, 'st-2');

      messenger.setMockMethodCallHandler(channel, null);
    });

    test('supports injected custom linkStream and rejects mismatched state',
        () async {
      final controller = StreamController<String>.broadcast();
      addTearDown(controller.close);

      final listener = OAuthSchemeListener(
        linkStream: controller.stream,
        getInitialLinkOverride: () async => null,
      );
      addTearDown(listener.dispose);

      final future = listener.waitForCallback(expectedState: 'expected');
      await Future<void>.delayed(Duration.zero);
      controller.add(
        'discordorb://auth/callback?ticket=t1&state=forged-state',
      );

      await expectLater(
        future,
        throwsA(
          isA<OrbException>().having(
            (e) => e.code,
            'code',
            'oauth_state_mismatch',
          ),
        ),
      );
    });
  });

  group('TokenManager & AuthRepositoryImpl', () {
    test('validateAndProbeBackend, desktop signInWithDiscord, and signOut',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
        defaultDeviceName: 'MacBook Pro',
      );

      String? capturedAuthHeaderOnLogout;
      Map<String, dynamic>? capturedExchangeBody;

      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          if (request.method == 'GET' && request.url.path == '/healthz') {
            return http.Response(
              jsonEncode(<String, dynamic>{
                'status': 'ok',
                'setup_required': false,
                'missing_env_names': <String>[],
              }),
              200,
            );
          }
          if (request.method == 'POST' &&
              request.url.path == '/api/v1/auth/exchange') {
            capturedExchangeBody =
                jsonDecode(request.body) as Map<String, dynamic>;
            return http.Response(
              jsonEncode(
                _makeTokens(
                  accessToken: 'synthetic-access-login',
                  refreshToken: 'synthetic-refresh-login',
                ).toJson(),
              ),
              200,
            );
          }
          if (request.method == 'POST' &&
              request.url.path == '/api/v1/auth/logout') {
            capturedAuthHeaderOnLogout = request.headers['authorization'];
            return http.Response(
              jsonEncode(<String, dynamic>{'revoked': true}),
              200,
            );
          }
          return http.Response('not found', 404);
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => DateTime.utc(2026, 11, 19, 12, 0),
      );

      final browserLauncher = _RecordingBrowserLauncher();
      browserLauncher.onLaunch = (Uri loginUri) async {
        expect(loginUri.scheme, 'https');
        expect(loginUri.path, '/auth/discord/login');
        expect(loginUri.queryParameters['code_challenge_method'], 'S256');
        final redirect =
            Uri.parse(loginUri.queryParameters['redirect_uri']!);
        final state = loginUri.queryParameters['state']!;
        expect(redirect.scheme, 'http');
        expect(redirect.host, '127.0.0.1');

        await _withRealLoopbackHttpClient((rawHttp) async {
          final req = await rawHttp.getUrl(
            redirect.replace(
              queryParameters: <String, String>{
                'ticket': 'synthetic-exchange-ticket',
                'state': state,
              },
            ),
          );
          final resp = await req.close();
          await resp.drain<void>();
        });
      };

      final authRepo = AuthRepositoryImpl(
        identityStore: identityStore,
        httpClient: httpClient,
        tokenManager: tokenManager,
        browserLauncher: browserLauncher,
        platform: OrbPlatform.macos,
      );

      final health =
          await authRepo.validateAndProbeBackend('https://orb.example.com');
      expect(health.setupRequired, isFalse);

      await authRepo.configureBackend('https://orb.example.com');
      final tokens = await authRepo.signInWithDiscord();
      expect(tokens.accessToken, 'synthetic-access-login');
      expect(capturedExchangeBody, isNotNull);
      expect(capturedExchangeBody!['ticket'], 'synthetic-exchange-ticket');
      expect(capturedExchangeBody!['platform'], 'macos');
      expect(
        PkcePair.computeS256Challenge(
          capturedExchangeBody!['code_verifier'] as String,
        ),
        browserLauncher.launchedUris.single.queryParameters['code_challenge'],
      );
      expect(await authRepo.loadStoredSession(), tokens);

      await identityStore.saveSelectedChannel('g1:c1');
      await authRepo.signOut();
      expect(
        capturedAuthHeaderOnLogout,
        'Bearer synthetic-access-login',
      );
      expect(await authRepo.loadStoredSession(), isNull);
      expect(await identityStore.readSelectedChannel(), isNull);
    });

    test(
      'desktop signInWithDiscord(launchBrowser: false) emits URI without launching browser and completes on loopback callback',
      () async {
        final kvStore = InMemorySecureKeyValueStore();
        final identityStore = DeviceIdentityStore(
          store: kvStore,
          defaultPlatform: OrbPlatform.macos,
        );
        final mockHttp = MockClient((http.Request request) async {
          if (request.url.path == '/api/v1/auth/exchange') {
            final now = DateTime.now().toUtc();
            return http.Response(
              jsonEncode(<String, dynamic>{
                'access_token': 'manual-link-access',
                'refresh_token': 'manual-link-refresh',
                'access_expires_at':
                    now.add(const Duration(minutes: 15)).toIso8601String(),
                'session_expires_at':
                    now.add(const Duration(days: 30)).toIso8601String(),
              }),
              200,
              headers: const <String, String>{
                'content-type': 'application/json',
              },
            );
          }
          return http.Response('Not found', 404);
        });
        final httpClient = OrbHttpClient(inner: mockHttp);
        addTearDown(httpClient.close);

        final tokenManager = TokenManager(
          httpClient: httpClient,
          identityStore: identityStore,
        );
        final browserLauncher = _RecordingBrowserLauncher();

        final authRepo = AuthRepositoryImpl(
          identityStore: identityStore,
          httpClient: httpClient,
          tokenManager: tokenManager,
          browserLauncher: browserLauncher,
          platform: OrbPlatform.macos,
        );
        await authRepo.configureBackend('https://orb.example.com');

        Uri? emittedUri;
        final tokens = await authRepo.signInWithDiscord(
          launchBrowser: false,
          onAuthorizationUriReady: (Uri loginUri) {
            emittedUri = loginUri;
            final redirect = Uri.parse(loginUri.queryParameters['redirect_uri']!);
            final state = loginUri.queryParameters['state']!;
            Future<void>.microtask(() async {
              await _withRealLoopbackHttpClient((rawHttp) async {
                final req = await rawHttp.getUrl(
                  redirect.replace(
                    queryParameters: <String, String>{
                      'ticket': 'manual-ticket',
                      'state': state,
                    },
                  ),
                );
                final resp = await req.close();
                await resp.drain<void>();
              });
            });
          },
        );

        expect(emittedUri, isNotNull);
        expect(emittedUri!.path, '/auth/discord/login');
        expect(browserLauncher.launchedUris, isEmpty);
        expect(tokens.accessToken, 'manual-link-access');
      },
    );

    test('Android signInWithDiscord uses custom scheme listener', () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.android,
        defaultDeviceName: 'Pixel Test',
      );

      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          if (request.url.path == '/api/v1/auth/exchange') {
            final body = jsonDecode(request.body) as Map<String, dynamic>;
            expect(body['platform'], 'android');
            return http.Response(
              jsonEncode(
                _makeTokens(accessToken: 'synthetic-android-access').toJson(),
              ),
              200,
            );
          }
          return http.Response('unexpected', 500);
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => DateTime.utc(2026, 11, 19, 12, 0),
      );

      final linkController = StreamController<String>.broadcast();
      addTearDown(linkController.close);
      final schemeListener = OAuthSchemeListener(
        linkStream: controllerStream(linkController),
        getInitialLinkOverride: () async => null,
      );
      addTearDown(schemeListener.dispose);

      final browserLauncher = _RecordingBrowserLauncher()
        ..onLaunch = (Uri loginUri) async {
          expect(
            loginUri.queryParameters['redirect_uri'],
            'discordorb://auth/callback',
          );
          final state = loginUri.queryParameters['state']!;
          scheduleMicrotask(() {
            linkController.add(
              'discordorb://auth/callback?ticket=synthetic-android-ticket&state=$state',
            );
          });
        };

      final authRepo = AuthRepositoryImpl(
        identityStore: identityStore,
        httpClient: httpClient,
        tokenManager: tokenManager,
        browserLauncher: browserLauncher,
        schemeListener: schemeListener,
        platform: OrbPlatform.android,
      );

      await authRepo.configureBackend('https://orb.example.com');
      final tokens = await authRepo.signInWithDiscord();
      expect(tokens.accessToken, 'synthetic-android-access');
    });

    test('concurrent refreshAccessToken calls execute POST /api/v1/auth/refresh once',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 19, 12, 0);
      await identityStore.configureBackend('https://orb.example.com');
      await identityStore.saveSessionTokens(
        'https://orb.example.com',
        _makeTokens(
          accessToken: 'synthetic-old-access',
          refreshToken: 'synthetic-old-refresh',
          now: fixedNow,
        ),
      );

      var refreshCallCount = 0;
      final gate = Completer<void>();
      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          expect(request.url.path, '/api/v1/auth/refresh');
          refreshCallCount++;
          await gate.future;
          return http.Response(
            jsonEncode(
              _makeTokens(
                accessToken: 'synthetic-rotated-access',
                refreshToken: 'synthetic-rotated-refresh',
                now: fixedNow,
              ).toJson(),
            ),
            200,
          );
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );

      final futures = List<Future<OrbSessionTokens>>.generate(
        5,
        (_) => tokenManager.refreshAccessToken('https://orb.example.com'),
      );
      await Future<void>.delayed(Duration.zero);
      gate.complete();

      final results = await Future.wait(futures);
      expect(refreshCallCount, 1);
      for (final result in results) {
        expect(result.accessToken, 'synthetic-rotated-access');
        expect(result.refreshToken, 'synthetic-rotated-refresh');
      }
    });

    test('401 on refresh deletes stored tokens and throws sessionExpired',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 19, 12, 0);
      await identityStore.configureBackend('https://orb.example.com');
      await identityStore.saveSessionTokens(
        'https://orb.example.com',
        _makeTokens(now: fixedNow),
      );

      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          return http.Response(
            jsonEncode(<String, String>{
              'code': 'token_reused',
              'detail': 'Refresh token was already rotated.',
            }),
            401,
          );
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );

      await expectLater(
        tokenManager.refreshAccessToken('https://orb.example.com'),
        throwsA(
          isA<OrbException>()
              .having((e) => e.state, 'state', OrbPreviewState.sessionExpired)
              .having((e) => e.code, 'code', 'token_reused'),
        ),
      );
      expect(
        await identityStore.readSessionTokens('https://orb.example.com'),
        isNull,
      );
    });
  });

  group('PreviewRepositoryImpl', () {
    test('fetchEligibleGuilds retries once after serialized 401 refresh',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 19, 12, 0);
      const backend = 'https://orb.example.com';
      await identityStore.configureBackend(backend);
      await identityStore.saveSessionTokens(
        backend,
        _makeTokens(
          accessToken: 'synthetic-expired-access',
          refreshToken: 'synthetic-refresh-1',
          now: fixedNow,
        ),
      );

      var refreshCount = 0;
      var channelAttempts = 0;
      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          if (request.url.path == '/api/v1/channels') {
            channelAttempts++;
            final auth = request.headers['authorization'];
            if (auth == 'Bearer synthetic-expired-access') {
              return http.Response(
                jsonEncode(<String, String>{
                  'code': 'session_expired',
                  'detail': 'Access token expired',
                }),
                401,
              );
            }
            if (auth == 'Bearer synthetic-fresh-access') {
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
                          'channel_id': 'c-1',
                          'channel_name': 'general',
                        },
                      ],
                    },
                  ],
                }),
                200,
              );
            }
          }
          if (request.url.path == '/api/v1/auth/refresh') {
            refreshCount++;
            return http.Response(
              jsonEncode(
                _makeTokens(
                  accessToken: 'synthetic-fresh-access',
                  refreshToken: 'synthetic-refresh-2',
                  now: fixedNow,
                ).toJson(),
              ),
              200,
            );
          }
          return http.Response('unexpected', 500);
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );
      final previewRepo = PreviewRepositoryImpl(
        httpClient: httpClient,
        tokenManager: tokenManager,
        backendBaseUrlProvider: () => backend,
      );

      final guilds = await previewRepo.fetchEligibleGuilds();
      expect(refreshCount, 1);
      expect(channelAttempts, 2);
      expect(guilds, hasLength(1));
      expect(guilds.single.channels.single.channelName, 'general');
    });

    test('fetchLatestMessages keeps single in-flight request and discards late responses',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 19, 12, 0);
      const backend = 'https://orb.example.com';
      await identityStore.configureBackend(backend);
      await identityStore.saveSessionTokens(
        backend,
        _makeTokens(accessToken: 'synthetic-valid-access', now: fixedNow),
      );

      final firstGate = Completer<void>();
      final secondGate = Completer<void>();

      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          if (request.url.path.contains('/c-1/messages')) {
            await firstGate.future;
            return http.Response(
              jsonEncode(<String, dynamic>{
                'guild_id': 'g-1',
                'channel_id': 'c-1',
                'messages': <Map<String, dynamic>>[
                  <String, dynamic>{
                    'id': 'stale-msg',
                    'author_name': 'old',
                    'timestamp': '2026-11-19T11:00:00Z',
                    'content': 'stale response',
                  },
                ],
              }),
              200,
            );
          }
          if (request.url.path.contains('/c-2/messages')) {
            await secondGate.future;
            return http.Response(
              jsonEncode(<String, dynamic>{
                'guild_id': 'g-1',
                'channel_id': 'c-2',
                'messages': <Map<String, dynamic>>[
                  <String, dynamic>{
                    'id': 'fresh-msg',
                    'author_name': 'alice',
                    'timestamp': '2026-11-19T11:59:00Z',
                    'content': 'latest message',
                  },
                ],
              }),
              200,
            );
          }
          return http.Response('unexpected', 404);
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );
      final previewRepo = PreviewRepositoryImpl(
        httpClient: httpClient,
        tokenManager: tokenManager,
        backendBaseUrlProvider: () => backend,
      );

      final token1 = Object();
      final token2 = Object();

      final f1 = previewRepo.fetchLatestMessages(
        guildId: 'g-1',
        channelId: 'c-1',
        requestToken: token1,
      );
      expect(previewRepo.activeRequestToken, token1);

      final f2 = previewRepo.fetchLatestMessages(
        guildId: 'g-1',
        channelId: 'c-2',
        requestToken: token2,
      );
      expect(previewRepo.activeRequestToken, token2);

      await expectLater(
        f1,
        throwsA(
          isA<OrbException>().having((e) => e.code, 'code', 'preview_cancelled'),
        ),
      );

      // Complete second request first, then release delayed first response.
      secondGate.complete();
      final messages2 = await f2;
      expect(messages2, hasLength(1));
      expect(messages2.single.id, 'fresh-msg');

      firstGate.complete();
      await Future<void>.delayed(Duration.zero);
      expect(previewRepo.cachedMessages?.single.id, 'fresh-msg');

      // cancelActivePreview & clearMemory discard in-flight and cached state.
      final token3 = Object();
      final f3 = previewRepo.fetchLatestMessages(
        guildId: 'g-1',
        channelId: 'c-1',
        requestToken: token3,
      );
      previewRepo.clearMemory();
      await expectLater(
        f3,
        throwsA(
          isA<OrbException>().having((e) => e.code, 'code', 'preview_cancelled'),
        ),
      );
      expect(previewRepo.cachedMessages, isNull);
      expect(previewRepo.cachedGuilds, isNull);
      expect(previewRepo.activeRequestToken, isNull);
    });

    test('discards in-flight preview response when session epoch changes',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 19, 12, 0);
      const backend = 'https://orb.example.com';
      await identityStore.configureBackend(backend);
      await identityStore.saveSessionTokens(
        backend,
        _makeTokens(accessToken: 'synthetic-access', now: fixedNow),
      );

      final gate = Completer<void>();
      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          await gate.future;
          return http.Response(
            jsonEncode(<String, dynamic>{
              'guild_id': 'g-1',
              'channel_id': 'c-1',
              'messages': <Map<String, dynamic>>[
                <String, dynamic>{
                  'id': 'm-old-session',
                  'author_name': 'bob',
                  'timestamp': '2026-11-19T11:00:00Z',
                  'content': 'should be discarded',
                },
              ],
            }),
            200,
          );
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );
      final previewRepo = PreviewRepositoryImpl(
        httpClient: httpClient,
        tokenManager: tokenManager,
        backendBaseUrlProvider: () => backend,
      );

      final future = previewRepo.fetchLatestMessages(
        guildId: 'g-1',
        channelId: 'c-1',
        requestToken: Object(),
      );
      final expectation = expectLater(
        future,
        throwsA(
          isA<OrbException>().having((e) => e.code, 'code', 'preview_cancelled'),
        ),
      );
      await Future<void>.delayed(Duration.zero);

      // Session invalidated before HTTP response resolves.
      await tokenManager.invalidateSession(backend);
      gate.complete();

      await expectation;
      expect(previewRepo.cachedMessages, isNull);
    });

    test('maps 401, 403, 503, 429, and network errors to typed OrbException',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 19, 12, 0);
      const backend = 'https://orb.example.com';

      var nextChannelId = '';
      final httpClient = OrbHttpClient(
        inner: MockClient((request) async {
          if (request.url.path == '/api/v1/auth/refresh') {
            return http.Response(
              jsonEncode(<String, String>{
                'code': 'session_revoked',
                'detail': 'Revoked',
              }),
              401,
            );
          }
          switch (nextChannelId) {
            case '401':
              return http.Response(
                jsonEncode(<String, String>{
                  'code': 'session_expired',
                  'detail': 'Expired',
                }),
                401,
              );
            case '403':
              return http.Response(
                jsonEncode(<String, String>{
                  'code': 'access_denied',
                  'detail': 'No permission',
                }),
                403,
              );
            case '503':
              return http.Response(
                jsonEncode(<String, String>{
                  'code': 'bot_unavailable',
                  'detail': 'Bot offline',
                }),
                503,
              );
            case '429':
              return http.Response(
                jsonEncode(<String, String>{
                  'code': 'rate_limited',
                  'detail': 'Slow down',
                }),
                429,
                headers: const <String, String>{'retry-after': '12'},
              );
            case 'net':
              throw const SocketException('Connection refused');
            default:
              return http.Response('ok', 200);
          }
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );
      final previewRepo = PreviewRepositoryImpl(
        httpClient: httpClient,
        tokenManager: tokenManager,
        backendBaseUrlProvider: () => backend,
      );

      Future<void> seedTokens() async {
        await identityStore.configureBackend(backend);
        await identityStore.saveSessionTokens(
          backend,
          _makeTokens(accessToken: 'synthetic-access', now: fixedNow),
        );
      }

      await seedTokens();
      nextChannelId = '403';
      await expectLater(
        previewRepo.fetchLatestMessages(
          guildId: 'g',
          channelId: '403',
          requestToken: Object(),
        ),
        throwsA(
          isA<OrbException>()
              .having((e) => e.state, 'state', OrbPreviewState.accessDenied)
              .having((e) => e.statusCode, 'statusCode', 403),
        ),
      );

      nextChannelId = '503';
      await expectLater(
        previewRepo.fetchLatestMessages(
          guildId: 'g',
          channelId: '503',
          requestToken: Object(),
        ),
        throwsA(
          isA<OrbException>()
              .having((e) => e.state, 'state', OrbPreviewState.botUnavailable)
              .having((e) => e.statusCode, 'statusCode', 503),
        ),
      );

      nextChannelId = '429';
      await expectLater(
        previewRepo.fetchLatestMessages(
          guildId: 'g',
          channelId: '429',
          requestToken: Object(),
        ),
        throwsA(
          isA<OrbException>()
              .having((e) => e.state, 'state', OrbPreviewState.rateLimited)
              .having((e) => e.statusCode, 'statusCode', 429)
              .having(
                (e) => e.retryAfter,
                'retryAfter',
                const Duration(seconds: 12),
              ),
        ),
      );

      nextChannelId = 'net';
      await expectLater(
        previewRepo.fetchLatestMessages(
          guildId: 'g',
          channelId: 'net',
          requestToken: Object(),
        ),
        throwsA(
          isA<OrbException>().having(
            (e) => e.state,
            'state',
            OrbPreviewState.networkError,
          ),
        ),
      );

      nextChannelId = '401';
      await expectLater(
        previewRepo.fetchLatestMessages(
          guildId: 'g',
          channelId: '401',
          requestToken: Object(),
        ),
        throwsA(
          isA<OrbException>().having(
            (e) => e.state,
            'state',
            OrbPreviewState.sessionExpired,
          ),
        ),
      );
    });

    test('SSE parser handles multi-chunk UTF-8, comments, and event types',
        () async {
      final raw = ': keepalive\r\n\r\n'
          'event: ready\n'
          'data: {"guild_id":"g-1","channel_id":"c-1"}\n\n'
          'event: message_create\n'
          'data: {"type":"message_create","guild_id":"g-1","channel_id":"c-1",'
          '"message":{"id":"m-1","author_name":"한글유저","timestamp":"2026-11-25T12:00:00Z","content":"안녕하세요 👋"}}\n\n'
          'event: message_update\n'
          'data: {"type":"message_update","guild_id":"g-1","channel_id":"c-1",'
          '"message":{"id":"m-1","content":"수정됨"}}\n\n'
          'event: message_delete\n'
          'data: {"type":"message_delete","guild_id":"g-1","channel_id":"c-1","message_id":"m-1"}\n\n';
      final bytes = utf8.encode(raw);
      // Slice into tiny 7-byte chunks to split multi-byte UTF-8 sequences & lines.
      final chunks = <List<int>>[];
      for (var i = 0; i < bytes.length; i += 7) {
        final end = (i + 7 > bytes.length) ? bytes.length : i + 7;
        chunks.add(bytes.sublist(i, end));
      }

      final frames = await parseSseByteStream(
        Stream<List<int>>.fromIterable(chunks),
      ).toList();

      expect(frames, hasLength(4));
      final events = frames
          .map(
            (SseFrame f) => ChannelMessageEvent.fromSseFrame(
              eventName: f.event,
              data: f.data,
            ),
          )
          .whereType<ChannelMessageEvent>()
          .toList();

      expect(events, hasLength(4));
      expect(events[0].type, ChannelMessageEventType.ready);
      expect(events[1].type, ChannelMessageEventType.create);
      expect(events[1].message?.authorName, '한글유저');
      expect(events[1].message?.content, '안녕하세요 👋');
      expect(events[2].type, ChannelMessageEventType.update);
      expect(events[2].messageId, 'm-1');
      expect(events[2].content, '수정됨');
      expect(events[3].type, ChannelMessageEventType.delete);
      expect(events[3].messageId, 'm-1');
    });

    test('subscribeToChannelMessages refreshes on 401, streams events, and cancels cleanly',
        () async {
      final kvStore = InMemorySecureKeyValueStore();
      final identityStore = DeviceIdentityStore(
        store: kvStore,
        defaultPlatform: OrbPlatform.macos,
      );
      final fixedNow = DateTime.utc(2026, 11, 25, 12, 0);
      const backend = 'https://orb.example.com';
      await identityStore.configureBackend(backend);
      await identityStore.saveSessionTokens(
        backend,
        _makeTokens(
          accessToken: 'expired-stream-access',
          refreshToken: 'refresh-1',
          now: fixedNow,
        ),
      );

      final sseChunks = StreamController<List<int>>();
      var streamCancelled = false;
      sseChunks.onCancel = () {
        streamCancelled = true;
      };
      var refreshCalls = 0;
      var streamRequests = 0;

      final httpClient = OrbHttpClient(
        inner: MockClient.streaming((request, _) async {
          if (request.url.path == '/api/v1/auth/refresh') {
            refreshCalls += 1;
            final payload = utf8.encode(
              jsonEncode(
                _makeTokens(
                  accessToken: 'fresh-stream-access',
                  refreshToken: 'refresh-2',
                  now: fixedNow,
                ).toJson(),
              ),
            );
            return http.StreamedResponse(
              Stream<List<int>>.value(payload),
              200,
              headers: const <String, String>{'content-type': 'application/json'},
            );
          }
          if (request.url.path == '/api/v1/guilds/g-1/channels/c-1/stream') {
            streamRequests += 1;
            expect(request.headers['accept'], 'text/event-stream');
            if (request.headers['authorization'] ==
                'Bearer expired-stream-access') {
              return http.StreamedResponse(
                Stream<List<int>>.value(
                  utf8.encode('{"code":"token_expired","detail":"Expired"}'),
                ),
                401,
              );
            }
            expect(
              request.headers['authorization'],
              'Bearer fresh-stream-access',
            );
            return http.StreamedResponse(
              sseChunks.stream,
              200,
              headers: const <String, String>{
                'content-type': 'text/event-stream',
              },
            );
          }
          return http.StreamedResponse(const Stream<List<int>>.empty(), 404);
        }),
      );
      addTearDown(httpClient.close);

      final tokenManager = TokenManager(
        httpClient: httpClient,
        identityStore: identityStore,
        now: () => fixedNow,
      );
      final previewRepo = PreviewRepositoryImpl(
        httpClient: httpClient,
        tokenManager: tokenManager,
        backendBaseUrlProvider: () => backend,
      );

      final received = <ChannelMessageEvent>[];
      final sub = previewRepo
          .subscribeToChannelMessages(
            guildId: 'g-1',
            channelId: 'c-1',
            requestToken: Object(),
          )
          .listen(received.add);

      sseChunks.add(
        utf8.encode('event: ready\ndata: {"guild_id":"g-1","channel_id":"c-1"}\n\n'),
      );
      sseChunks.add(
        utf8.encode(
          'event: message_create\n'
          'data: {"type":"message_create","guild_id":"g-1","channel_id":"c-1",'
          '"message":{"id":"m-live","author_name":"Alice","timestamp":"2026-11-25T12:05:00Z","content":"Live!"}}\n\n',
        ),
      );

      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(refreshCalls, 1);
      expect(streamRequests, 2);
      expect(received, hasLength(2));
      expect(received[0].type, ChannelMessageEventType.ready);
      expect(received[1].message?.content, 'Live!');
      expect(previewRepo.hasActiveStream, isTrue);

      // clearMemory() immediately cancels underlying HTTP stream subscription.
      previewRepo.clearMemory();
      await Future<void>.delayed(Duration.zero);
      expect(streamCancelled, isTrue);
      expect(previewRepo.hasActiveStream, isFalse);

      await sub.cancel();
      await sseChunks.close();
    });
  });
}

Stream<String> controllerStream(StreamController<String> controller) =>
    controller.stream;
