// DutchPharaoh: delete shared photos/videos from the device gallery once they
// have been backed up to Ente.
//
// Flow:
// 1. Native side (SharedOriginals.kt) remembers the content URIs of an
//    incoming share and resolves them to MediaStore IDs.
// 2. When the user picks an album, [takeOriginalsFor] maps the shared files to
//    those IDs. Resolved items are uploaded as the original device asset (with
//    full metadata, incl. location) instead of the cache copy.
// 3. [onUploadCompleted] is called by FileUploader after a successful upload.
//    The asset is queued and removed from the device (trash or permanent)
//    while the app is in the foreground.

import 'dart:async';
import 'dart:io';

import 'package:ente_photos_platform/ente_photos_platform.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:fluttertoast/fluttertoast.dart';
import 'package:logging/logging.dart';
import 'package:path/path.dart';
import 'package:photo_manager/photo_manager.dart';
import 'package:photos/core/event_bus.dart';
import 'package:photos/db/files_db.dart';
import 'package:photos/events/local_photos_updated_event.dart';
import 'package:photos/service_locator.dart';
import 'package:receive_sharing_intent/receive_sharing_intent.dart';
import 'package:shared_preferences/shared_preferences.dart';

class SharedOriginalsCleanupService with WidgetsBindingObserver {
  SharedOriginalsCleanupService._();

  static final instance = SharedOriginalsCleanupService._();

  static const _channel = MethodChannel('io.ente.photos/shared_originals');
  static const _kEnabled = 'dp.delete_shared_originals_after_upload';
  static const _kPermanent = 'dp.delete_shared_originals_permanently';
  static const _kTracked = 'dp.shared_originals_tracked';
  static const _kReady = 'dp.shared_originals_ready';
  static const _kDiagLog = 'dp.shared_originals_diag_log';

  final _logger = Logger('SharedOriginalsCleanup');
  bool _observing = false;
  bool _flushing = false;
  bool _flushAgain = false;

  SharedPreferences get _prefs => ServiceLocator.instance.prefs;

  /// Keeps the last diagnostic lines so they can be read in settings.
  void _record(String message) {
    _logger.info('[diag] $message');
    try {
      final now = DateTime.now();
      final t = '${now.hour.toString().padLeft(2, '0')}:'
          '${now.minute.toString().padLeft(2, '0')}:'
          '${now.second.toString().padLeft(2, '0')}';
      final log = List<String>.of(_prefs.getStringList(_kDiagLog) ?? [])
        ..add('$t $message');
      final trimmed = log.length > 60 ? log.sublist(log.length - 60) : log;
      unawaited(_prefs.setStringList(_kDiagLog, trimmed));
    } catch (_) {}
  }

  List<String> get diagnosticsLog {
    return List<String>.of(_prefs.getStringList(_kDiagLog) ?? []).reversed.toList();
  }

  Future<void> clearDiagnostics() => _prefs.remove(_kDiagLog);

  /// Temporary diagnostics: short Android toast + log line.
  void _diag(String message) {
    _record(message);
    // Dart-side toast as well, in case the native channel is unavailable.
    Fluttertoast.showToast(
      msg: 'Ente-opruimen: $message',
      toastLength: Toast.LENGTH_LONG,
    ).catchError((Object _) => null);
    _channel
        .invokeMethod<void>('toast', {'message': 'Ente-opruimen: $message'})
        .catchError((Object _) {});
  }

  bool get isSupported => Platform.isAndroid;

  bool get isEnabled => isSupported && (_prefs.getBool(_kEnabled) ?? false);

  Future<void> setEnabled(bool value) => _prefs.setBool(_kEnabled, value);

  bool get deletePermanently => _prefs.getBool(_kPermanent) ?? false;

  Future<void> setDeletePermanently(bool value) =>
      _prefs.setBool(_kPermanent, value);

  /// Call once from the foreground app start.
  void init() {
    if (!isSupported || _observing) return;
    _observing = true;
    WidgetsBinding.instance.addObserver(this);
    unawaited(flush());
    // Uploads can finish in another isolate (background engine); poll so the
    // foreground app still picks up queued deletions.
    Timer.periodic(const Duration(seconds: 15), (_) {
      if (WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed) {
        unawaited(flush());
      }
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      unawaited(flush());
    }
  }

  /// Returns, for every shared file, the MediaStore ID of the original device
  /// asset, or null if it could not be resolved safely. Always drains the
  /// native pending list, even when the feature is disabled.
  Future<List<String?>> takeOriginalsFor(List<SharedMediaFile> shared) async {
    final result = List<String?>.filled(shared.length, null);
    if (!isSupported) return result;
    _diag('${shared.length} gedeeld bestand(en) ontvangen, aan=$isEnabled');
    List<dynamic>? raw;
    try {
      raw = await _channel.invokeListMethod<dynamic>('takePendingOriginals');
    } catch (e, s) {
      _logger.warning('takePendingOriginals failed', e, s);
      _diag('Android-koppeling mislukt: $e');
      return result;
    }
    if (!isEnabled) {
      _diag('functie staat uit');
      return result;
    }
    if (raw == null || raw.isEmpty) {
      _diag('geen originele URI ontvangen van Android');
      return result;
    }
    for (final m in raw.whereType<Map<dynamic, dynamic>>()) {
      _record('Android: ${m['debug'] ?? m}');
    }

    final entries = raw
        .whereType<Map<dynamic, dynamic>>()
        .map(
          (m) => (
            name: m['displayName'] as String?,
            id: m['mediaId'] as String?,
          ),
        )
        .toList();
    final used = <int>{};

    // Match on file name first (the sharing plugin names its cache copy after
    // the original display name), then fall back to position.
    for (var i = 0; i < shared.length; i++) {
      final name = basename(shared[i].path);
      final matches = <int>[
        for (var j = 0; j < entries.length; j++)
          if (!used.contains(j) && entries[j].name == name) j,
      ];
      if (matches.length == 1) {
        used.add(matches.first);
        result[i] = entries[matches.first].id;
      }
    }
    if (entries.length == shared.length) {
      for (var i = 0; i < shared.length; i++) {
        if (result[i] == null && !used.contains(i) && entries[i].name == null) {
          used.add(i);
          result[i] = entries[i].id;
        }
      }
    }
    final names = shared.map((f) => basename(f.path)).join(', ');
    final nativeInfo = entries
        .map((e) => '${e.name ?? "?"}=${e.id ?? "geen id"}')
        .join(', ');
    _diag(
      'gekoppeld ${result.whereType<String>().length}/${shared.length} '
      '(gedeeld: $names; Android: $nativeInfo)',
    );
    return result;
  }

  /// Marks device assets that must be removed once their upload succeeds.
  Future<void> track(Iterable<String> localIDs) async {
    final ids = localIDs.toSet();
    if (ids.isEmpty) return;
    await _prefs.reload();
    final tracked = _getSet(_kTracked)..addAll(ids);
    await _prefs.setStringList(_kTracked, tracked.toList());
    _diag('${ids.length} origineel/originelen gemarkeerd ($ids)');
  }

  /// Called by FileUploader after a file was uploaded (or mapped to an
  /// existing upload).
  Future<void> onUploadCompleted(String? localID) async {
    if (localID == null || !isSupported) return;
    await _prefs.reload();
    final tracked = _getSet(_kTracked);
    if (tracked.isNotEmpty) {
      _record('upload klaar voor $localID, gemarkeerd=$tracked');
    }
    if (!tracked.remove(localID)) return;
    _diag('back-up klaar voor $localID, verwijderen...');
    final ready = _getSet(_kReady)..add(localID);
    await _prefs.setStringList(_kTracked, tracked.toList());
    await _prefs.setStringList(_kReady, ready.toList());
    _logger.info('Shared original $localID backed up, queued for deletion');
    unawaited(flush());
  }

  /// Removes all backed-up shared originals from the device. Only runs while
  /// the app is in the foreground, because Android may need to show a
  /// confirmation dialog (none is shown when "Media management" is allowed).
  Future<void> flush() async {
    if (!isSupported) return;
    if (_flushing) {
      _flushAgain = true;
      return;
    }
    _flushing = true;
    try {
      do {
        _flushAgain = false;
        await _flushOnce();
      } while (_flushAgain);
    } finally {
      _flushing = false;
    }
  }

  Future<void> _flushOnce() async {
    await _prefs.reload();
    final ready = _getSet(_kReady);
    if (ready.isEmpty) return;
    if (!isEnabled) {
      // Feature switched off in the meantime: keep the photos.
      await _prefs.setStringList(_kReady, []);
      return;
    }
    final state = WidgetsBinding.instance.lifecycleState;
    if (state != AppLifecycleState.resumed) {
      _record('verwijderen uitgesteld, app-status=$state');
      return;
    }
    // Give the share sheet / progress dialog a moment to settle.
    await Future<void>.delayed(const Duration(milliseconds: 600));

    final ids = ready.toList();
    final removed = <String>{};
    final handled = <String>{};
    try {
      final LocalMediaMutationResult result = deletePermanently
          ? await LocalMediaClient.instance.deleteAssets(ids)
          : await LocalMediaClient.instance.moveToTrash(ids);
      _diag(
        '${deletePermanently ? "verwijderen" : "prullenbak"}: '
        'status=${result.status.name}, gelukt=${result.affectedIDs}, '
        'niet gevonden=${result.missingIDs}',
      );
      handled
        ..addAll(result.affectedIDs)
        ..addAll(result.missingIDs);
      if (result.isCancelled) {
        _logger.info('User declined deleting ${ids.length} shared originals');
        handled.addAll(ids);
      } else {
        removed.addAll(result.affectedIDs);
      }
    } on UnsupportedError {
      // Android 10 and lower.
      final deleted = await PhotoManager.editor.deleteWithIds(ids);
      removed.addAll(deleted);
      handled.addAll(ids);
    } catch (e, s) {
      // e.g. activity detached; retry on next resume.
      _logger.warning('Deleting shared originals failed', e, s);
      _diag('verwijderen mislukt: $e');
      return;
    }

    final remaining = _getSet(_kReady)..removeAll(handled);
    await _prefs.setStringList(_kReady, remaining.toList());

    if (removed.isNotEmpty) {
      _logger.info('Removed ${removed.length} shared originals from device');
      final list = removed.toList();
      final files = await FilesDB.instance.getLocalFiles(list);
      await FilesDB.instance.deleteLocalFiles(list);
      if (files.isNotEmpty) {
        Bus.instance.fire(
          LocalPhotosUpdatedEvent(files, source: 'deleteSharedOriginals'),
        );
      }
    }
  }

  Set<String> _getSet(String key) =>
      (_prefs.getStringList(key) ?? const <String>[]).toSet();
}
