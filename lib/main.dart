import 'dart:async';
import 'dart:math';
import 'dart:ui';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'serpent.dart';

const native = MethodChannel('mixdj');
const cyan = violet, pink = Color(0xFF7B2CBF);
typedef Data = Map<String, dynamic>;

Data fresh(int id) => {
      'id': id, 'speed': 1.0, 'pitch': 1.0, 'd8': 0.0, 'reverb': 0.0, 'bass': 0.0, 'beat': 0.0,
      'bpm': 0.0, 'key': -1, 'energy': 0.5, 'size': 1.0, 'time': 0.6, 'linked': true,
    };
Data data(dynamic m) => Map<String, dynamic>.from(m as Map);
double num_(dynamic v) => (v as num).toDouble();
Color songColor(double e) => Color.lerp(const Color(0xFF7C4DFF), const Color(0xFFD94BF4), e.clamp(0.0, 1.0))!;

void main() => runApp(MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
          useMaterial3: true,
          brightness: Brightness.dark,
          fontFamily: 'Outfit',
          fontFamilyFallback: const ['Tajawal'],
          scaffoldBackgroundColor: Colors.black),
      builder: (_, child) => Directionality(textDirection: TextDirection.ltr, child: child!),
      home: const Intro(),
    ));

class Glass extends StatelessWidget {
  const Glass({super.key, required this.child, required this.onTap, this.color, this.width, this.height = 50});
  final Widget child;
  final VoidCallback onTap;
  final Color? color;
  final double? width;
  final double height;
  @override
  Widget build(BuildContext context) => Padding(
        padding: const EdgeInsets.all(4),
        child: ClipRRect(
          borderRadius: BorderRadius.circular(height),
          child: BackdropFilter(
            filter: ImageFilter.blur(sigmaX: 14, sigmaY: 14),
            child: InkWell(
              onTap: onTap,
              child: Container(
                width: width,
                height: height,
                padding: EdgeInsets.symmetric(horizontal: width == null ? 20 : 0),
                decoration: BoxDecoration(
                  borderRadius: BorderRadius.circular(height),
                  border: Border.all(color: Colors.white24),
                  gradient: LinearGradient(
                    begin: Alignment.topCenter,
                    end: Alignment.bottomCenter,
                    colors: color == null ? const [Color(0x33FFFFFF), Color(0x0DFFFFFF)] : [color!, pink.withValues(alpha: 0.5)],
                  ),
                ),
                child: Center(widthFactor: 1, child: child),
              ),
            ),
          ),
        ),
      );
}

/// Black background with a breathing light from the bottom.
class Glow extends StatefulWidget {
  const Glow({super.key, required this.color, required this.child});
  final Color color;
  final Widget child;
  @override
  State<Glow> createState() => _GlowState();
}

class _GlowState extends State<Glow> with SingleTickerProviderStateMixin {
  late final c = AnimationController(vsync: this, duration: const Duration(seconds: 4))..repeat(reverse: true);
  @override
  void dispose() {
    c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
        animation: c,
        child: SafeArea(child: widget.child),
        builder: (_, child) => DecoratedBox(
          decoration: BoxDecoration(
            gradient: RadialGradient(
              center: const Alignment(0, 1.2),
              radius: 1 + 0.15 * c.value,
              colors: [widget.color, const Color(0x448E24FF), Colors.transparent],
            ),
          ),
          child: child,
        ),
      );
}

/// Opening screen: waves open up, the coil climbs, and the logo appears inside it.
class Intro extends StatefulWidget {
  const Intro({super.key});
  @override
  State<Intro> createState() => _IntroState();
}

class _IntroState extends State<Intro> with SingleTickerProviderStateMixin {
  late final c = AnimationController(vsync: this, duration: const Duration(milliseconds: 5200));
  @override
  void initState() {
    super.initState();
    c.addStatusListener((status) {
      if (status != AnimationStatus.completed || !mounted) return;
      Navigator.pushReplacement(context, PageRouteBuilder(
        transitionDuration: const Duration(milliseconds: 600),
        pageBuilder: (_, __, ___) => const Library(),
        transitionsBuilder: (_, a, __, child) => FadeTransition(opacity: a, child: child),
      ));
    });
    c.forward();
  }

  @override
  void dispose() {
    c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        body: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: () => c.value = 1,
          child: AnimatedBuilder(
            animation: c,
            builder: (_, __) {
              double stage(double from, double to) => Curves.easeInOutCubic.transform(((c.value - from) / (to - from)).clamp(0.0, 1.0));
              return Stack(fit: StackFit.expand, children: [
                PhaseFlow(builder: (t) => CustomPaint(painter: SerpentWaves(t, open: stage(0, 0.45), power: 1.6 - stage(0.4, 0.9)))),
                SerpentStage(
                  size: MediaQuery.sizeOf(context).width * 0.98,
                  grow: stage(0.15, 0.65),
                  reveal: stage(0.38, 0.75),
                  speed: 1.5,
                ),
              ]);
            },
          ),
        ),
      );
}

class Library extends StatefulWidget {
  const Library({super.key});
  @override
  State<Library> createState() => _LibraryState();
}

class _LibraryState extends State<Library> {
  List<Data>? songs;
  final projects = <int, Data>{};
  final art = <int, Future<Uint8List?>>{};
  int? current;
  bool playing = false, denied = false;
  String query = '';
  List<Data> get shown => songs!.where((s) => '${s['title']} ${s['artist']}'.toLowerCase().contains(query)).toList();

  @override
  void initState() {
    super.initState();
    start();
  }

  Future<void> start() async {
    if (await native.invokeMethod('permission') != true) {
      setState(() => denied = true);
      return;
    }
    final list = (await native.invokeListMethod('songs'))!.map(data).toList();
    for (final p in (await native.invokeListMethod('projects'))!.map(data)) {
      projects[p['id'] as int] = p;
    }
    setState(() {
      songs = list;
      denied = false;
    });
  }

  Future<void> listen(int id) async {
    if (current != id) {
      await native.invokeMethod('load', {'id': id, 'p': fresh(id)});
      setState(() {
        current = id;
        playing = true;
      });
      return;
    }
    final now = await native.invokeMethod<bool>('toggle');
    setState(() => playing = now ?? false);
  }

  Future<void> open(Data song) async {
    await Navigator.push(context, PageRouteBuilder(
      pageBuilder: (_, __, ___) => Studio(song: song, songs: songs!, projects: projects),
      transitionsBuilder: (_, a, __, child) => FadeTransition(opacity: a, child: child),
    ));
    // Reload so a newly saved mix shows up in the library
    final list = (await native.invokeListMethod('songs'))!.map(data).toList();
    setState(() {
      songs = list;
      current = null;
      playing = false;
    });
  }

  Widget row(Data s) {
    final id = s['id'] as int;
    final added = projects.containsKey(id);
    return ListTile(
      onTap: () => added ? open(s) : listen(id),
      leading: FutureBuilder<Uint8List?>(
        future: art[id] ??= native.invokeMethod<Uint8List>('art', {'id': id}),
        builder: (_, shot) => CircleAvatar(
          backgroundColor: Colors.white10,
          backgroundImage: shot.data == null ? null : MemoryImage(shot.data!),
          child: shot.data == null ? const Icon(Icons.music_note, color: cyan) : null,
        ),
      ),
      title: Text(s['title'] as String, maxLines: 1, overflow: TextOverflow.ellipsis),
      subtitle: Text(s['artist'] as String, maxLines: 1),
      trailing: Row(mainAxisSize: MainAxisSize.min, children: [
        Glass(width: 42, height: 42, onTap: () => listen(id), child: Icon(current == id && playing ? Icons.pause : Icons.play_arrow)),
        Glass(
          width: 42,
          height: 42,
          color: added ? cyan : null,
          onTap: () async {
            if (added) {
              projects.remove(id);
              await native.invokeMethod('delete', {'id': id});
            } else {
              projects[id] = fresh(id);
              await native.invokeMethod('save', {'p': projects[id]});
            }
            setState(() {});
          },
          child: Icon(added ? Icons.check : Icons.add),
        ),
      ]),
    );
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        body: Glow(
          color: const Color(0x5500E5FF),
          child: Column(children: [
            const SerpentStage(size: 190),
            Text('Library • Tap an added song to edit', style: Theme.of(context).textTheme.titleMedium),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
              child: TextField(
                onChanged: (v) => setState(() => query = v.trim().toLowerCase()),
                decoration: InputDecoration(
                  hintText: 'Search songs',
                  prefixIcon: const Icon(Icons.search),
                  filled: true,
                  fillColor: Colors.white10,
                  border: OutlineInputBorder(borderRadius: BorderRadius.circular(40), borderSide: BorderSide.none),
                ),
              ),
            ),
            Expanded(
              child: denied
                  ? Center(child: Glass(onTap: start, child: const Text('Allow access to music')))
                  : songs == null
                      ? const Center(child: CircularProgressIndicator())
                      : ListView.builder(itemCount: shown.length, itemBuilder: (_, i) => row(shown[i])),
            ),
            if (current != null)
              Glass(
                height: 58,
                onTap: () => listen(current!),
                child: Row(children: [
                  Expanded(child: Text(songs!.firstWhere((s) => s['id'] == current)['title'] as String, maxLines: 1)),
                  Icon(playing ? Icons.pause : Icons.play_arrow),
                ]),
              ),
          ]),
        ),
      );
}

class Studio extends StatefulWidget {
  const Studio({super.key, required this.song, required this.songs, required this.projects});
  final Data song;
  final List<Data> songs;
  final Map<int, Data> projects;
  @override
  State<Studio> createState() => _StudioState();
}

class _StudioState extends State<Studio> {
  late final int id = widget.song['id'] as int;
  late Data p = Map.of(widget.projects[id]!);
  Data? other;
  bool playScreen = false, busy = false, playing = false;
  int position = 0, duration = 0;
  String message = '';
  bool exporting = false;
  String task = 'Export';
  int percent = 0;
  String? outcome;
  Timer? timer;

  @override
  void initState() {
    super.initState();
    native.invokeMethod('load', {'id': id, 'p': p});
    timer = Timer.periodic(const Duration(milliseconds: 200), (_) async {
      if (exporting) {
        final v = await native.invokeMethod<int>('progress') ?? 0;
        if (mounted && exporting) setState(() => percent = max(percent, v));
        return;
      }
      final s = data(await native.invokeMethod('state'));
      if (!mounted) return;
      setState(() {
        playing = s['playing'] as bool;
        position = s['position'] as int;
        duration = s['duration'] as int;
        if (s['error'] != null) message = 'Playback error: ${s['error']}';
      });
    });
  }

  @override
  void dispose() {
    timer?.cancel();
    native.invokeMethod('stop');
    super.dispose();
  }

  Future<void> update(Data changes) async {
    setState(() {
      p = {...p, ...changes};
      if (changes.containsKey('pitch')) p['linked'] = changes['linked'] ?? false;
      if (p['linked'] == true) p['pitch'] = p['speed'];
    });
    widget.projects[id] = p;
    await native.invokeMethod('apply', {'p': p});
    await native.invokeMethod('save', {'p': p});
  }

  Future<void> work(Future<void> Function() job) async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await job();
    } on PlatformException catch (e) {
      message = 'Error: ${e.message}';
    }
    if (mounted) setState(() => busy = false);
  }

  Widget toggle(String label, String field, double on, [double off = 0]) => Glass(
        color: num_(p[field]) != off ? songColor(num_(p['energy'])) : null,
        onTap: () => update({field: num_(p[field]) != off ? off : on}),
        child: Text(label),
      );

  Widget preset(String label, bool active, double speed, double bass, double reverb, double time) => Glass(
        color: active ? songColor(num_(p['energy'])) : null,
        onTap: () => update({
          'speed': active ? 1.0 : speed,
          'pitch': active ? 1.0 : speed,
          'reverb': active ? 0.0 : reverb,
          'time': active ? 0.6 : time,
          'size': 1.0,
          'linked': true,
          'bass': num_(p['beat']) > 0 ? num_(p['beat']) * 0.4 : (active ? 0.0 : bass),
        }),
        child: Text(label),
      );

  Widget slider(String label, String field, double min, double max) => Column(children: [
        Text('$label ${num_(p[field]).toStringAsFixed(2)}'),
        Slider(value: num_(p[field]).clamp(min, max), min: min, max: max, activeColor: songColor(num_(p['energy'])), onChanged: (v) => field == 'speed' || field == 'pitch'
                ? setState(() {
                    p = {...p, field: v};
                    if (field == 'pitch') p['linked'] = false;
                  })
                : update({field: v}),
            onChangeEnd: (v) => update({field: v})),
      ]);

  void pickMashup() {
    final others = widget.songs.where((s) => s['id'] != id && widget.projects.containsKey(s['id'])).toList();
    showModalBottomSheet(
      context: context,
      backgroundColor: const Color(0xFF111114),
      builder: (sheet) => ListView(children: [
        if (others.isEmpty) const ListTile(title: Text('Add another song to your projects first')),
        if (others.isNotEmpty) const ListTile(title: Text('الأغنية المفتوحة هي اللي هتبدأ، اختار التانية اللي تدخل معاها')),
        if (other != null)
          ListTile(
            leading: const Icon(Icons.close),
            title: const Text('Remove mashup'),
            onTap: () {
              Navigator.pop(sheet);
              work(() async {
                await native.invokeMethod('load', {'id': id, 'p': p});
                other = null;
                message = '';
              });
            },
          ),
        for (final s in others)
          ListTile(
            title: Text(s['title'] as String),
            onTap: () {
              Navigator.pop(sheet);
              work(() async {
                setState(() {
                  task = 'Mashup';
                  exporting = true;
                  percent = 0;
                  outcome = null;
                });
                try {
                  final r = data(await native.invokeMethod('mashup', {'a': id, 'b': s['id'], 'pa': p, 'pb': widget.projects[s['id']]}));
                  p = data(r['pa']);
                  other = data(widget.projects[s['id']]);
                  other!['id'] = s['id'];
                  message = r['info'] as String;
                } on PlatformException catch (e) {
                  outcome = 'Mashup failed: ${e.message}';
                }
                if (mounted) setState(() => exporting = false);
              });
            },
          ),
      ]),
    );
  }

  Future<void> export() => work(() async {
        setState(() {
          task = 'Export';
          exporting = true;
          percent = 0;
          outcome = null;
        });
        try {
          outcome = await native.invokeMethod<String>('export', {'a': id, 'pa': p, 'b': other?['id'], 'pb': other});
        } on PlatformException catch (e) {
          outcome = 'Export failed: ${e.message}';
        }
        if (mounted) setState(() => exporting = false);
      });

  Widget exportPanel(Color color) {
    final failed = outcome?.startsWith('$task failed') ?? false;
    final value = exporting ? percent / 100 : (failed ? 0.0 : 1.0);
    return Positioned.fill(
      child: ColoredBox(
        color: Colors.black87,
        child: Center(
          child: Padding(
            padding: const EdgeInsets.all(32),
            child: Column(mainAxisSize: MainAxisSize.min, children: [
              Text(exporting ? '${task == 'Export' ? 'Exporting' : 'Mixing'}... $percent%' : (failed ? '$task failed' : 'Done 100%'),
                  style: const TextStyle(fontSize: 24, fontWeight: FontWeight.w700)),
              const SizedBox(height: 20),
              Container(
                height: 14,
                decoration: BoxDecoration(borderRadius: BorderRadius.circular(14), border: Border.all(color: Colors.white24), color: Colors.white10),
                alignment: Alignment.centerLeft,
                child: AnimatedFractionallySizedBox(
                  duration: const Duration(milliseconds: 250),
                  widthFactor: value,
                  heightFactor: 1,
                  child: DecoratedBox(
                    decoration: BoxDecoration(
                      borderRadius: BorderRadius.circular(14),
                      gradient: LinearGradient(colors: [cyan, color, pink]),
                      boxShadow: [BoxShadow(color: color.withValues(alpha: 0.8), blurRadius: 14)],
                    ),
                  ),
                ),
              ),
              const SizedBox(height: 16),
              if (!exporting) ...[
                SelectableText(outcome ?? '', textAlign: TextAlign.center),
                Glass(color: color, onTap: () => setState(() => outcome = null), child: const Text('Close')),
              ],
            ]),
          ),
        ),
      ),
    );
  }

  String clock(int ms) => '${ms ~/ 60000}:${(ms ~/ 1000 % 60).toString().padLeft(2, '0')}';

  @override
  Widget build(BuildContext context) {
    final color = songColor(num_(p['energy']));
    final bpm = num_(p['bpm']);
    final key = p['key'] as int;
    const names = ['C', 'C#', 'D', 'D#', 'E', 'F', 'F#', 'G', 'G#', 'A', 'A#', 'B'];
    final edit = [
      SerpentStage(
        size: 310,
        color: color,
        bpm: bpm > 0 ? bpm : 60,
        speed: num_(p['speed']) * (1 + num_(p['d8'])),
        power: 0.5 + num_(p['bass']) + num_(p['beat']) * 0.5 + num_(p['reverb']) * 0.3,
      ),
      if (bpm > 0)
        Row(mainAxisAlignment: MainAxisAlignment.center, children: [
          Glass(onTap: () => update({'bpm': bpm / 2}), child: const Text('BPM ÷2')),
          Glass(onTap: () => update({'bpm': bpm * 2}), child: const Text('BPM ×2')),
        ]),
      Wrap(alignment: WrapAlignment.center, children: [
        preset('Slow', num_(p['speed']) < 1, 0.85, 0.15, 0.4, 0.55),
        preset('Speed Up', num_(p['speed']) > 1, 1.25, 0.25, 0.12, 0.3),
        toggle('8D', 'd8', 0.8),
        toggle('Reverb', 'reverb', 0.5),
        Glass(
          color: (num_(p['pitch']) - 1.12).abs() < 0.001 ? color : null,
          onTap: () => update({'pitch': (num_(p['pitch']) - 1.12).abs() < 0.001 ? 1.0 : 1.12}),
          child: const Text('Pitch'),
        ),
        Glass(
          color: num_(p['beat']) > 0 ? color : null,
          onTap: () {
            final v = num_(p['beat']) > 0 ? 0.0 : 0.7;
            update({'beat': v, 'bass': v * 0.4});
          },
          child: const Text('Beats'),
        ),
      ]),
      Glass(color: color, onTap: () => work(() async {
        await update(data(await native.invokeMethod('auto', {'id': id, 'p': p})));
        await native.invokeMethod('play');
      }), child: Text(busy ? 'Analyzing...' : '✨ Auto Tune')),
      Glass(
        onTap: () => update({'speed': 1.0, 'pitch': 1.0, 'd8': 0.0, 'reverb': 0.0, 'bass': 0.0, 'beat': 0.0, 'size': 1.0, 'time': 0.6, 'linked': true}),
        child: const Text('Reset'),
      ),
      Glass(color: other == null ? null : color, onTap: pickMashup, child: const Text('Mashup')),
      Glass(onTap: () => setState(() => playScreen = true), child: const Text('Player')),
    ];
    final play = [
      SizedBox(
        height: 220,
        child: PhaseFlow(
          speed: playing ? num_(p['speed']) : 0.15,
          builder: (t) => CustomPaint(size: Size.infinite, painter: SerpentWaves(t, color: color, power: playing ? 1 + num_(p['bass']) : 0.3)),
        ),
      ),
      Center(child: Text('${clock(position)} / ${clock(duration)}', style: const TextStyle(fontSize: 22))),
      slider('Beat power', 'beat', 0, 1),
      slider('Speed', 'speed', 0.5, 1.5),
      slider('Pitch', 'pitch', 0.7, 1.3),
      slider('8D amount', 'd8', 0, 1),
      slider('Reverb amount', 'reverb', 0, 1),
      slider('Room size', 'size', 0.5, 1.5),
      slider('Reverb time', 'time', 0, 1),
      Glass(color: p['linked'] == true ? color : null, onTap: () => update({'linked': p['linked'] != true}), child: const Text('Link pitch to speed')),
      Center(child: Glass(width: 96, height: 96, color: color, onTap: () => native.invokeMethod('toggle'), child: Icon(playing ? Icons.pause : Icons.play_arrow, size: 44))),
      Glass(color: color, onTap: export, child: const Text('Save & Export')),
    ];
    return PopScope(
      canPop: !playScreen && !exporting,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop && !exporting) setState(() => playScreen = false);
      },
      child: Scaffold(
        body: Stack(fit: StackFit.expand, children: [
          Glow(
          color: color.withValues(alpha: playScreen ? 0.8 : 0.35),
          child: AnimatedSwitcher(
            duration: const Duration(milliseconds: 450),
            child: ListView(key: ValueKey(playScreen), padding: const EdgeInsets.all(16), children: [
              Align(alignment: AlignmentDirectional.centerStart, child: Glass(width: 46, height: 46, onTap: () => Navigator.maybePop(context), child: const Icon(Icons.arrow_back))),
              Text(widget.song['title'] as String, textAlign: TextAlign.center, style: Theme.of(context).textTheme.titleLarge),
              Text(bpm > 0 && key >= 0 ? '${bpm.round()} BPM • ${names[key % 12]}${key >= 12 ? 'm' : ''}' : 'Not analyzed yet', textAlign: TextAlign.center),
              ...(playScreen ? play : edit),
              Text(message, textAlign: TextAlign.center),
            ]),
          ),
        ),
          if (exporting || outcome != null) exportPanel(color),
        ]),
      ),
    );
  }
}
