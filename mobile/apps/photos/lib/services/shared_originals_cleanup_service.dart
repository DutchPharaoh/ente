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

  final _logger = Logger('SharedOriginalsCleanup');
  bool _observing = false;
  bool _flushing = false;
  bool _flushAgain = false;

  SharedPreferences get _prefs => ServiceLocator.instance.prefs;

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
    List<dynamic>? raw;
    try {
      raw = await _channel.invokeListMethod<dynamic>('takePendingOriginals');
    } catch (e, s) {
      _logger.warning('takePendingOriginals failed', e, s);
      return result;
    }
    if (!isEnabled || raw == null || raw.isEmpty) return result;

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
    _logger.info(
      'Resolved ${result.whereType<String>().length}/${shared.length} '
      'shared files to device assets',
    );
    return result;
  }

  /// Marks device assets that must be removed once their upload succeeds.
  Future<void> track(Iterable<String> localIDs) async {
    final ids = localIDs.toSet();
    if (ids.isEmpty) return;
    final tracked = _getSet(_kTracked)..addAll(ids);
    await _prefs.setStringList(_kTracked, tracked.toList());
    _logger.info('Tracking ${ids.length} shared originals for deletion');
  }

  /// Called by FileUploader after a file was uploaded (or mapped to an
  /// existing upload).
  Future<void> onUploadCompleted(String? localID) async {
    if (localID == null || !isSupported) return;
    final tracked = _getSet(_kTracked);
    if (!tracked.remove(localID)) return;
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
    final ready = _getSet(_kReady);
    if (ready.isEmpty) return;
    if (!isEnabled) {
      // Feature switched off in the meantime: keep the photos.
      await _prefs.setStringList(_kReady, []);
      return;
    }
    if (WidgetsBinding.instance.lifecycleState != AppLifecycleState.resumed) {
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
