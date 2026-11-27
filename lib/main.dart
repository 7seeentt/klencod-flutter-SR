import 'dart:async';
import 'dart:typed_data';
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:video_player/video_player.dart';

const MethodChannel _ch = MethodChannel('screenrec/native');
final GlobalKey<ScaffoldMessengerState> msgKey = GlobalKey<ScaffoldMessengerState>();

void toast(String m) {
  msgKey.currentState
    ?..hideCurrentSnackBar()
    ..showSnackBar(SnackBar(content: Text(m)));
}

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const App());
}

class App extends StatelessWidget {
  const App({super.key});

  ThemeData _theme(Brightness b) => ThemeData(
        useMaterial3: true,
        colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF5B4FE0), brightness: b),
      );

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      scaffoldMessengerKey: msgKey,
      debugShowCheckedModeBanner: false,
      title: 'مسجّل الشاشة',
      theme: _theme(Brightness.light),
      darkTheme: _theme(Brightness.dark),
      themeMode: ThemeMode.system,
      builder: (context, child) => Directionality(textDirection: TextDirection.rtl, child: child!),
      home: const Shell(),
    );
  }
}

// ============================================================ state

class Settings {
  int resolution = 1080;
  int fps = 30;
  int bitrate = 8;
  int countdown = 3;
  bool audio = true;
  bool stopOnScreenOff = true;

  Map<String, dynamic> toMap() => {
        'resolution': resolution,
        'fps': fps,
        'bitrate': bitrate,
        'countdown': countdown,
        'audio': audio,
        'stopOnScreenOff': stopOnScreenOff,
      };

  void fromMap(Map<dynamic, dynamic> m) {
    resolution = (m['resolution'] as int?) ?? 1080;
    fps = (m['fps'] as int?) ?? 30;
    bitrate = (m['bitrate'] as int?) ?? 8;
    countdown = (m['countdown'] as int?) ?? 3;
    audio = (m['audio'] as bool?) ?? true;
    stopOnScreenOff = (m['stopOnScreenOff'] as bool?) ?? true;
  }
}

class AppState extends ChangeNotifier {
  final Settings s = Settings();
  int status = 0; // 0 idle, 1 recording, 2 paused
  int elapsed = 0;
  int? countdown;
  bool busy = false;
  int libraryVersion = 0;
  String? savedUri;
  Timer? _timer;
  bool _polling = false;

  Future<void> init() async {
    try {
      final m = await _ch.invokeMapMethod<dynamic, dynamic>('loadSettings');
      if (m != null) s.fromMap(m);
    } catch (_) {}
    notifyListeners();
    _timer = Timer.periodic(const Duration(milliseconds: 300), (_) => _poll());
  }

  Future<void> _poll() async {
    if (_polling) return;
    _polling = true;
    try {
      final m = await _ch.invokeMapMethod<dynamic, dynamic>('getState');
      if (m != null) {
        final ns = (m['status'] as num?)?.toInt() ?? 0;
        final ne = (m['elapsed'] as num?)?.toInt() ?? 0;
        final saved = m['saved'] as String?;
        var changed = ns != status || ne != elapsed;
        status = ns;
        elapsed = ne;
        if (saved != null) {
          savedUri = saved;
          libraryVersion++;
          changed = true;
        }
        if (changed) notifyListeners();
      }
    } catch (_) {
    } finally {
      _polling = false;
    }
  }

  void update(void Function() change) {
    change();
    notifyListeners();
    _ch.invokeMethod('saveSettings', s.toMap()).catchError((_) {});
  }

  Future<bool> _askAudio(BuildContext context) async {
    final r = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (c) => AlertDialog(
        title: const Text('إذن الصوت الداخلي'),
        content: const Text(
            'يشترط أندرويد منح إذن «تسجيل الصوت» لأي تطبيق يلتقط صوت الجهاز الداخلي. '
            'التطبيق لا يستخدم الميكروفون إطلاقاً ولا يسجّل صوت المحيط؛ '
            'الإذن مطلوب من النظام فقط لالتقاط صوت التشغيل الداخلي.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('بدون صوت')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('متابعة')),
        ],
      ),
    );
    return r == true;
  }

  Future<void> startRecording(BuildContext context) async {
    if (busy || status != 0) return;
    busy = true;
    notifyListeners();
    try {
      var audio = s.audio;
      if (audio) {
        final has = await _ch.invokeMethod<bool>('hasAudioPermission') ?? false;
        if (!has) {
          if (!context.mounted) return;
          audio = await _askAudio(context);
        }
      }
      final ok = await _ch.invokeMethod<bool>('prepare', {'audio': audio}) ?? false;
      if (!ok) {
        toast('لم تتم الموافقة على تسجيل الشاشة');
        return;
      }
      for (var i = s.countdown; i > 0; i--) {
        countdown = i;
        notifyListeners();
        await Future<void>.delayed(const Duration(seconds: 1));
      }
      countdown = null;
      notifyListeners();
      final args = s.toMap();
      args['audio'] = audio;
      await _ch.invokeMethod('begin', args);
    } on PlatformException catch (e) {
      toast(e.message ?? 'تعذّر بدء التسجيل');
    } catch (_) {
      toast('تعذّر بدء التسجيل');
    } finally {
      busy = false;
      countdown = null;
      notifyListeners();
    }
  }

  Future<void> pause() => _ch.invokeMethod('pause');
  Future<void> resume() => _ch.invokeMethod('resume');
  Future<void> stop() => _ch.invokeMethod('stop');

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }
}

String fmtTime(int ms) {
  final t = ms ~/ 1000;
  final h = t ~/ 3600, m = (t % 3600) ~/ 60, sec = t % 60;
  final mm = m.toString().padLeft(2, '0'), ss = sec.toString().padLeft(2, '0');
  return h > 0 ? '$h:$mm:$ss' : '$mm:$ss';
}

String fmtSize(int b) {
  if (b >= 1024 * 1024 * 1024) return '${(b / (1024 * 1024 * 1024)).toStringAsFixed(2)} غ.ب';
  if (b >= 1024 * 1024) return '${(b / (1024 * 1024)).toStringAsFixed(1)} م.ب';
  return '${(b / 1024).toStringAsFixed(0)} ك.ب';
}

String fmtDate(int ms) {
  final d = DateTime.fromMillisecondsSinceEpoch(ms);
  String p(int v) => v.toString().padLeft(2, '0');
  return '${d.year}/${p(d.month)}/${p(d.day)}  ${p(d.hour)}:${p(d.minute)}';
}

class Rec {
  final String uri;
  final String name;
  final int duration;
  final int date;
  final int size;
  Rec(this.uri, this.name, this.duration, this.date, this.size);

  factory Rec.fromMap(Map<dynamic, dynamic> m) => Rec(
        m['uri'] as String,
        (m['name'] as String?) ?? 'video.mp4',
        (m['duration'] as num?)?.toInt() ?? 0,
        (m['date'] as num?)?.toInt() ?? 0,
        (m['size'] as num?)?.toInt() ?? 0,
      );

  String get baseName =>
      name.toLowerCase().endsWith('.mp4') ? name.substring(0, name.length - 4) : name;
}

// ============================================================ shell

class Shell extends StatefulWidget {
  const Shell({super.key});

  @override
  State<Shell> createState() => _ShellState();
}

class _ShellState extends State<Shell> {
  final AppState app = AppState();
  int tab = 0;

  @override
  void initState() {
    super.initState();
    app.addListener(_onApp);
    app.init();
  }

  void _onApp() {
    if (app.savedUri != null) {
      app.savedUri = null;
      msgKey.currentState
        ?..hideCurrentSnackBar()
        ..showSnackBar(SnackBar(
          content: const Text('تم حفظ التسجيل في Movies/ScreenRec'),
          action: SnackBarAction(
            label: 'التسجيلات',
            onPressed: () {
              if (mounted) setState(() => tab = 1);
            },
          ),
        ));
    }
  }

  @override
  void dispose() {
    app.removeListener(_onApp);
    app.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: IndexedStack(
          index: tab,
          children: [
            RecordPage(app: app),
            LibraryPage(app: app, active: tab == 1),
            SettingsPage(app: app),
          ],
        ),
      ),
      bottomNavigationBar: NavigationBar(
        selectedIndex: tab,
        onDestinationSelected: (i) => setState(() => tab = i),
        destinations: const [
          NavigationDestination(
              icon: Icon(Icons.fiber_manual_record_outlined),
              selectedIcon: Icon(Icons.fiber_manual_record),
              label: 'تسجيل'),
          NavigationDestination(
              icon: Icon(Icons.video_library_outlined),
              selectedIcon: Icon(Icons.video_library),
              label: 'التسجيلات'),
          NavigationDestination(
              icon: Icon(Icons.settings_outlined), selectedIcon: Icon(Icons.settings), label: 'الإعدادات'),
        ],
      ),
    );
  }
}

// ============================================================ record page

class RecordPage extends StatelessWidget {
  final AppState app;
  const RecordPage({super.key, required this.app});

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: app,
      builder: (context, _) {
        final t = Theme.of(context).textTheme;
        final cs = Theme.of(context).colorScheme;
        final idle = app.status == 0;
        final s = app.s;
        final res = s.resolution == 1440 ? '2K' : '${s.resolution}p';
        final statusText = app.status == 1 ? 'جارٍ التسجيل' : (app.status == 2 ? 'متوقف مؤقتاً' : 'جاهز للتسجيل');

        return Stack(
          children: [
            Padding(
              padding: const EdgeInsets.all(20),
              child: Column(
                children: [
                  Align(
                    alignment: AlignmentDirectional.centerStart,
                    child: Text('مسجّل الشاشة', style: t.headlineSmall),
                  ),
                  Expanded(
                    child: Column(
                      mainAxisAlignment: MainAxisAlignment.center,
                      children: [
                        Text(
                          fmtTime(app.elapsed),
                          style: t.displayLarge?.copyWith(
                            fontFeatures: const [FontFeature.tabularFigures()],
                            color: app.status == 1 ? const Color(0xFFE5384B) : cs.onSurface,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(statusText, style: t.titleMedium?.copyWith(color: cs.onSurfaceVariant)),
                        const SizedBox(height: 40),
                        SizedBox(
                          height: 120,
                          child: AnimatedSwitcher(
                            duration: const Duration(milliseconds: 300),
                            transitionBuilder: (child, anim) =>
                                ScaleTransition(scale: anim, child: FadeTransition(opacity: anim, child: child)),
                            child: idle
                                ? Material(
                                    key: const ValueKey('rec'),
                                    color: const Color(0xFFE5384B),
                                    shape: const CircleBorder(),
                                    elevation: 6,
                                    child: InkWell(
                                      customBorder: const CircleBorder(),
                                      onTap: app.busy ? null : () => app.startRecording(context),
                                      child: const SizedBox(
                                        width: 120,
                                        height: 120,
                                        child: Icon(Icons.fiber_manual_record, size: 64, color: Colors.white),
                                      ),
                                    ),
                                  )
                                : Row(
                                    key: const ValueKey('controls'),
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      FilledButton.tonalIcon(
                                        onPressed: app.status == 2 ? app.resume : app.pause,
                                        icon: Icon(app.status == 2 ? Icons.play_arrow : Icons.pause),
                                        label: Text(app.status == 2 ? 'استكمال' : 'إيقاف مؤقت'),
                                        style: FilledButton.styleFrom(minimumSize: const Size(0, 56)),
                                      ),
                                      const SizedBox(width: 12),
                                      FilledButton.icon(
                                        onPressed: app.stop,
                                        icon: const Icon(Icons.stop),
                                        label: const Text('إنهاء'),
                                        style: FilledButton.styleFrom(
                                          minimumSize: const Size(0, 56),
                                          backgroundColor: const Color(0xFFE5384B),
                                          foregroundColor: Colors.white,
                                        ),
                                      ),
                                    ],
                                  ),
                          ),
                        ),
                      ],
                    ),
                  ),
                  Card(
                    elevation: 0,
                    color: cs.surfaceContainerHighest,
                    child: Padding(
                      padding: const EdgeInsets.all(16),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '$res • ${s.fps} إطار/ث • ${s.bitrate} ميغابت/ث • '
                            'الصوت الداخلي: ${s.audio ? 'مفعّل' : 'متوقف'}',
                            style: t.titleSmall,
                          ),
                          const SizedBox(height: 8),
                          Text(
                            'يعتمد التقاط الصوت الداخلي على إصدار أندرويد وعلى التطبيق المسجَّل؛ '
                            'بعض التطبيقات تمنع التقاط صوتها فيكون الفيديو صامتاً. لا يُستخدم الميكروفون أبداً.',
                            style: t.bodySmall?.copyWith(color: cs.onSurfaceVariant),
                          ),
                        ],
                      ),
                    ),
                  ),
                ],
              ),
            ),
            if (app.countdown != null)
              Positioned.fill(
                child: Container(
                  color: Colors.black87,
                  alignment: Alignment.center,
                  child: AnimatedSwitcher(
                    duration: const Duration(milliseconds: 250),
                    transitionBuilder: (child, anim) => ScaleTransition(scale: anim, child: child),
                    child: Text(
                      '${app.countdown}',
                      key: ValueKey(app.countdown),
                      style: const TextStyle(fontSize: 140, color: Colors.white, fontWeight: FontWeight.w300),
                    ),
                  ),
                ),
              ),
          ],
        );
      },
    );
  }
}

// ============================================================ library page

final Map<String, Uint8List?> _thumbCache = {};

Future<Uint8List?> _loadThumb(String uri) async {
  if (_thumbCache.containsKey(uri)) return _thumbCache[uri];
  Uint8List? bytes;
  try {
    bytes = await _ch.invokeMethod<Uint8List>('thumbnail', {'uri': uri});
  } catch (_) {}
  _thumbCache[uri] = bytes;
  return bytes;
}

class _Thumb extends StatefulWidget {
  final String uri;
  const _Thumb({super.key, required this.uri});

  @override
  State<_Thumb> createState() => _ThumbState();
}

class _ThumbState extends State<_Thumb> {
  late final Future<Uint8List?> _f = _loadThumb(widget.uri);

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    return FutureBuilder<Uint8List?>(
      future: _f,
      builder: (context, snap) {
        final b = snap.data;
        if (b == null) {
          return Container(
            color: cs.surfaceContainerHighest,
            child: Icon(Icons.movie_outlined, color: cs.onSurfaceVariant),
          );
        }
        return Image.memory(b, fit: BoxFit.cover, gaplessPlayback: true);
      },
    );
  }
}

class LibraryPage extends StatefulWidget {
  final AppState app;
  final bool active;
  const LibraryPage({super.key, required this.app, required this.active});

  @override
  State<LibraryPage> createState() => _LibraryPageState();
}

class _LibraryPageState extends State<LibraryPage> {
  List<Rec>? _items;
  int _ver = -1;

  @override
  void initState() {
    super.initState();
    widget.app.addListener(_check);
    _load();
  }

  void _check() {
    if (widget.app.libraryVersion != _ver) _load();
  }

  @override
  void didUpdateWidget(LibraryPage old) {
    super.didUpdateWidget(old);
    if (!old.active && widget.active) _load();
  }

  @override
  void dispose() {
    widget.app.removeListener(_check);
    super.dispose();
  }

  Future<void> _load() async {
    _ver = widget.app.libraryVersion;
    try {
      final l = await _ch.invokeListMethod<dynamic>('list') ?? <dynamic>[];
      final items = l.map((e) => Rec.fromMap(e as Map<dynamic, dynamic>)).toList();
      if (!mounted) return;
      setState(() => _items = items);
    } catch (_) {
      if (mounted) setState(() => _items = _items ?? <Rec>[]);
    }
  }

  Future<void> _action(String a, Rec r) async {
    switch (a) {
      case 'share':
        await _ch.invokeMethod('share', {'uri': r.uri});
        break;
      case 'external':
        final ok = await _ch.invokeMethod<bool>('openExternal', {'uri': r.uri}) ?? false;
        if (!ok) toast('لا يوجد تطبيق لتشغيل الفيديو');
        break;
      case 'folder':
        final ok = await _ch.invokeMethod<bool>('showInFolder') ?? false;
        if (!ok) toast('افتح مدير الملفات وانتقل إلى: Movies/ScreenRec');
        break;
      case 'rename':
        final n = await showDialog<String>(
          context: context,
          builder: (_) => _RenameDialog(initial: r.baseName),
        );
        if (n != null && n.trim().isNotEmpty) {
          final ok = await _ch.invokeMethod<bool>('rename', {'uri': r.uri, 'name': n.trim()}) ?? false;
          toast(ok ? 'تمت إعادة التسمية' : 'تعذّرت إعادة التسمية');
          await _load();
        }
        break;
      case 'delete':
        final yes = await showDialog<bool>(
          context: context,
          builder: (c) => AlertDialog(
            title: const Text('حذف التسجيل'),
            content: Text('هل تريد حذف «${r.baseName}» نهائياً؟'),
            actions: [
              TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('إلغاء')),
              FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('حذف')),
            ],
          ),
        );
        if (yes == true) {
          final ok = await _ch.invokeMethod<bool>('delete', {'uri': r.uri}) ?? false;
          toast(ok ? 'تم الحذف' : 'تعذّر الحذف');
          await _load();
        }
        break;
    }
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context).textTheme;
    final cs = Theme.of(context).colorScheme;
    final items = _items;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(20, 20, 20, 8),
          child: Text('التسجيلات', style: t.headlineSmall),
        ),
        Expanded(
          child: items == null
              ? const Center(child: CircularProgressIndicator())
              : RefreshIndicator(
                  onRefresh: _load,
                  child: items.isEmpty
                      ? ListView(
                          physics: const AlwaysScrollableScrollPhysics(),
                          children: [
                            const SizedBox(height: 120),
                            Icon(Icons.video_library_outlined, size: 64, color: cs.onSurfaceVariant),
                            const SizedBox(height: 12),
                            Center(
                              child: Text('لا توجد تسجيلات بعد',
                                  style: t.titleMedium?.copyWith(color: cs.onSurfaceVariant)),
                            ),
                          ],
                        )
                      : ListView.builder(
                          physics: const AlwaysScrollableScrollPhysics(),
                          padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
                          itemCount: items.length,
                          itemBuilder: (context, i) {
                            final r = items[i];
                            return Card(
                              elevation: 0,
                              color: cs.surfaceContainerHighest,
                              margin: const EdgeInsets.only(bottom: 10),
                              clipBehavior: Clip.antiAlias,
                              child: InkWell(
                                onTap: () => Navigator.push(
                                  context,
                                  MaterialPageRoute<void>(builder: (_) => PlayerPage(rec: r)),
                                ),
                                child: Padding(
                                  padding: const EdgeInsets.all(10),
                                  child: Row(
                                    children: [
                                      ClipRRect(
                                        borderRadius: BorderRadius.circular(12),
                                        child: SizedBox(
                                          width: 112,
                                          height: 70,
                                          child: _Thumb(key: ValueKey(r.uri), uri: r.uri),
                                        ),
                                      ),
                                      const SizedBox(width: 12),
                                      Expanded(
                                        child: Column(
                                          crossAxisAlignment: CrossAxisAlignment.start,
                                          children: [
                                            Text(r.baseName,
                                                maxLines: 1, overflow: TextOverflow.ellipsis, style: t.titleSmall),
                                            const SizedBox(height: 4),
                                            Text('${fmtTime(r.duration)} • ${fmtSize(r.size)}',
                                                style: t.bodySmall?.copyWith(color: cs.onSurfaceVariant)),
                                            Text(fmtDate(r.date),
                                                style: t.bodySmall?.copyWith(color: cs.onSurfaceVariant)),
                                          ],
                                        ),
                                      ),
                                      PopupMenuButton<String>(
                                        onSelected: (a) => _action(a, r),
                                        itemBuilder: (_) => const [
                                          PopupMenuItem(value: 'share', child: Text('مشاركة')),
                                          PopupMenuItem(value: 'rename', child: Text('إعادة تسمية')),
                                          PopupMenuItem(value: 'external', child: Text('فتح بتطبيق آخر')),
                                          PopupMenuItem(value: 'folder', child: Text('فتح في مدير الملفات')),
                                          PopupMenuItem(value: 'delete', child: Text('حذف')),
                                        ],
                                      ),
                                    ],
                                  ),
                                ),
                              ),
                            );
                          },
                        ),
                ),
        ),
      ],
    );
  }
}

class _RenameDialog extends StatefulWidget {
  final String initial;
  const _RenameDialog({required this.initial});

  @override
  State<_RenameDialog> createState() => _RenameDialogState();
}

class _RenameDialogState extends State<_RenameDialog> {
  late final TextEditingController _c = TextEditingController(text: widget.initial);

  @override
  void dispose() {
    _c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('إعادة تسمية'),
      content: TextField(controller: _c, autofocus: true, decoration: const InputDecoration(labelText: 'الاسم الجديد')),
      actions: [
        TextButton(onPressed: () => Navigator.pop(context), child: const Text('إلغاء')),
        FilledButton(onPressed: () => Navigator.pop(context, _c.text), child: const Text('حفظ')),
      ],
    );
  }
}

// ============================================================ player

class PlayerPage extends StatefulWidget {
  final Rec rec;
  const PlayerPage({super.key, required this.rec});

  @override
  State<PlayerPage> createState() => _PlayerPageState();
}

class _PlayerPageState extends State<PlayerPage> {
  late final VideoPlayerController _c = VideoPlayerController.contentUri(Uri.parse(widget.rec.uri));
  bool _error = false;

  @override
  void initState() {
    super.initState();
    _init();
  }

  Future<void> _init() async {
    try {
      await _c.initialize();
      if (!mounted) return;
      setState(() {});
      await _c.play();
    } catch (_) {
      if (mounted) setState(() => _error = true);
    }
  }

  @override
  void dispose() {
    _c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text(widget.rec.baseName, overflow: TextOverflow.ellipsis)),
      body: _error
          ? Center(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Text('تعذّر تشغيل الفيديو داخل التطبيق'),
                  const SizedBox(height: 12),
                  FilledButton(
                    onPressed: () => _ch.invokeMethod('openExternal', {'uri': widget.rec.uri}),
                    child: const Text('فتح بتطبيق آخر'),
                  ),
                ],
              ),
            )
          : !_c.value.isInitialized
              ? const Center(child: CircularProgressIndicator())
              : Column(
                  children: [
                    Expanded(
                      child: Center(
                        child: AspectRatio(aspectRatio: _c.value.aspectRatio, child: VideoPlayer(_c)),
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 16),
                      child: VideoProgressIndicator(_c, allowScrubbing: true),
                    ),
                    ValueListenableBuilder<VideoPlayerValue>(
                      valueListenable: _c,
                      builder: (context, v, _) => Padding(
                        padding: const EdgeInsets.all(12),
                        child: IconButton.filledTonal(
                          iconSize: 40,
                          onPressed: () => v.isPlaying ? _c.pause() : _c.play(),
                          icon: Icon(v.isPlaying ? Icons.pause : Icons.play_arrow),
                        ),
                      ),
                    ),
                  ],
                ),
    );
  }
}

// ============================================================ settings

Widget _section(BuildContext context, String title) => Padding(
      padding: const EdgeInsets.only(top: 24, bottom: 8),
      child: Text(title, style: Theme.of(context).textTheme.titleSmall),
    );

class SettingsPage extends StatelessWidget {
  final AppState app;
  const SettingsPage({super.key, required this.app});

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: app,
      builder: (context, _) {
        final s = app.s;
        final t = Theme.of(context).textTheme;
        final cs = Theme.of(context).colorScheme;
        return ListView(
          padding: const EdgeInsets.all(20),
          children: [
            Text('الإعدادات', style: t.headlineSmall),
            _section(context, 'دقة الفيديو'),
            SegmentedButton<int>(
              segments: const [
                ButtonSegment(value: 720, label: Text('720p')),
                ButtonSegment(value: 1080, label: Text('1080p')),
                ButtonSegment(value: 1440, label: Text('2K')),
              ],
              selected: {s.resolution},
              onSelectionChanged: (v) => app.update(() => s.resolution = v.first),
            ),
            Padding(
              padding: const EdgeInsets.only(top: 6),
              child: Text('إن لم يدعم جهازك الدقة المختارة تُخفَّض تلقائياً مع إشعارك.',
                  style: t.bodySmall?.copyWith(color: cs.onSurfaceVariant)),
            ),
            _section(context, 'معدل الإطارات (FPS)'),
            SegmentedButton<int>(
              segments: const [
                ButtonSegment(value: 30, label: Text('30')),
                ButtonSegment(value: 60, label: Text('60')),
              ],
              selected: {s.fps},
              onSelectionChanged: (v) => app.update(() => s.fps = v.first),
            ),
            _section(context, 'معدل البت: ${s.bitrate} ميغابت/ث'),
            Slider(
              min: 2,
              max: 40,
              divisions: 38,
              value: s.bitrate.clamp(2, 40).toDouble(),
              label: '${s.bitrate}',
              onChanged: (v) => app.update(() => s.bitrate = v.round()),
            ),
            _section(context, 'العد التنازلي قبل التسجيل'),
            SegmentedButton<int>(
              segments: const [
                ButtonSegment(value: 0, label: Text('بدون')),
                ButtonSegment(value: 3, label: Text('3 ث')),
                ButtonSegment(value: 5, label: Text('5 ث')),
                ButtonSegment(value: 10, label: Text('10 ث')),
              ],
              selected: {s.countdown},
              onSelectionChanged: (v) => app.update(() => s.countdown = v.first),
            ),
            const SizedBox(height: 16),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('تسجيل الصوت الداخلي'),
              subtitle: const Text('صوت الجهاز فقط، ولا يُستخدم الميكروفون أبداً.'),
              value: s.audio,
              onChanged: (v) => app.update(() => s.audio = v),
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('إيقاف التسجيل عند قفل الشاشة'),
              value: s.stopOnScreenOff,
              onChanged: (v) => app.update(() => s.stopOnScreenOff = v),
            ),
          ],
        );
      },
    );
  }
}
