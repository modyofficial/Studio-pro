import 'dart:math';
import 'dart:typed_data';
import 'dart:ui';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';

const violet = Color(0xFFB561FF), deep = Color(0xFF5B12A8), lilac = Color(0xFFF1E2FF);

/// A clock that keeps its phase when the speed changes, so lines never jump.
class PhaseFlow extends StatefulWidget {
  const PhaseFlow({super.key, this.speed = 1, required this.builder});
  final double speed;
  final Widget Function(double t) builder;
  @override
  State<PhaseFlow> createState() => _FlowState();
}

class _FlowState extends State<PhaseFlow> with SingleTickerProviderStateMixin {
  late final Ticker ticker;
  double t = 0;
  Duration last = Duration.zero;
  @override
  void initState() {
    super.initState();
    ticker = createTicker((now) {
      setState(() => t += (now - last).inMicroseconds / 1e6 * widget.speed);
      last = now;
    })..start();
  }

  @override
  void dispose() {
    ticker.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => RepaintBoundary(child: widget.builder(t));
}

/// The logo inside a coil of fine lines: half passes behind it, half in front.
class SerpentStage extends StatelessWidget {
  const SerpentStage({super.key, this.size = 300, this.color = violet, this.speed = 1, this.power = 0.5, this.bpm = 90, this.grow = 1, this.reveal = 1});
  final double size, speed, power, bpm, grow, reveal;
  final Color color;

  @override
  Widget build(BuildContext context) => Center(
        child: SizedBox.square(
          dimension: size,
          child: PhaseFlow(
            speed: speed,
            builder: (t) {
              final hit = exp(-((t * bpm / 60) % 1) * 6);
              return CustomPaint(
                painter: Coil(t, grow, color, power, false),
                foregroundPainter: Coil(t, grow, color, power, true),
                child: Transform.scale(
                  scale: 0.72 + 0.04 * power * hit,
                  child: ShaderMask(
                    blendMode: BlendMode.dstIn,
                    shaderCallback: (r) => LinearGradient(
                      begin: Alignment.bottomCenter,
                      end: Alignment.topCenter,
                      colors: const [Colors.white, Colors.transparent],
                      stops: [(reveal * 1.2 - 0.2).clamp(0.0, 1.0), (reveal * 1.2).clamp(0.0, 1.0)],
                    ).createShader(r),
                    child: Image.asset('assets/logo.png', fit: BoxFit.contain),
                  ),
                ),
              );
            },
          ),
        ),
      );
}

class Coil extends CustomPainter {
  Coil(this.t, this.grow, this.color, this.power, this.front);
  final double t, grow, power;
  final Color color;
  final bool front;
  static const strands = 34, steps = 130;

  @override
  void paint(Canvas canvas, Size size) {
    if (grow <= 0) return;
    final w = size.width, h = size.height;
    final paint = Paint()
      ..blendMode = BlendMode.plus
      ..strokeCap = StrokeCap.round;
    final buffer = Float32List(steps * 4);
    for (var s = 0; s < strands; s++) {
      final k = s / (strands - 1);
      var n = 0;
      var px = 0.0, py = 0.0, pz = 0.0;
      for (var i = 0; i <= steps; i++) {
        final v = i / steps * grow;
        final a = v * pi * 4.6 + t * 1.5 + k * 1.1;
        final r = w * (0.30 + 0.17 * sin(v * pi) + 0.025 * power * sin(v * 17 - t * 4 + k * 6));
        final x = w / 2 + r * cos(a);
        final y = h * (0.96 - 0.9 * v) + r * 0.2 * sin(a) + (k - 0.5) * h * 0.09 * sin(v * 9 - t);
        final z = sin(a);
        if (i > 0 && (z + pz > 0) == front) {
          buffer[n++] = px;
          buffer[n++] = py;
          buffer[n++] = x;
          buffer[n++] = y;
        }
        px = x;
        py = y;
        pz = z;
      }
      final edge = s == 0 || s == strands - 1;
      paint
        ..strokeWidth = edge ? 1.6 : 0.65
        ..color = Color.lerp(color, lilac, edge ? 0.8 : k * 0.4)!.withValues(alpha: front ? 0.5 : 0.22);
      canvas.drawRawPoints(PointMode.lines, Float32List.sublistView(buffer, 0, n), paint);
    }
  }

  @override
  bool shouldRepaint(Coil old) => true;
}

/// Full-width field: a hundred fine waves with scaled snakes swimming through them.
class SerpentWaves extends CustomPainter {
  SerpentWaves(this.t, {this.color = violet, this.power = 1, this.open = 1});
  final double t, power, open;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final w = size.width, h = size.height;
    final paint = Paint()
      ..blendMode = BlendMode.plus
      ..strokeCap = StrokeCap.round;
    const lines = 110, steps = 80;
    final pts = Float32List((steps + 1) * 2);
    for (var l = 0; l < lines; l++) {
      final k = l / (lines - 1);
      for (var i = 0; i <= steps; i++) {
        final u = i / steps;
        final swell = 0.25 + 0.75 * sin(pi * u);
        pts[i * 2] = u * w;
        pts[i * 2 + 1] = h / 2 +
            (k - 0.5) * h * 0.85 * open * (0.55 + 0.45 * sin(u * 5 - t * 0.8 + k * 2)) +
            h * 0.11 * power * swell * sin(u * 8 - t * 2.2 + k * 5) +
            h * 0.035 * power * sin(u * 21 + t * 3 + k * 17);
      }
      paint
        ..strokeWidth = l % 11 == 0 ? 1.2 : 0.5
        ..color = Color.lerp(deep, color, sin(pi * k))!.withValues(alpha: (l % 11 == 0 ? 0.55 : 0.22) * open);
      canvas.drawRawPoints(PointMode.polygon, pts, paint);
    }
    for (var j = 0; j < 5; j++) {
      final head = (t * (0.13 + j * 0.018) + j * 0.37) % 1.6 - 0.2;
      final base = h * (0.12 + 0.19 * j);
      Offset spine(double u) => Offset((j.isEven ? u : 1 - u) * w, base + sin(u * 13 - t * 1.7 + j) * h * 0.06 * (0.4 + power));
      for (var i = 44; i >= 0; i--) {
        final body = 1 - i / 45;
        final a = spine(head - i * 0.007), b = spine(head - (i + 1) * 0.007);
        paint
          ..strokeWidth = 1 + 8 * body
          ..color = Color.lerp(deep, color, body)!.withValues(alpha: 0.5 * body * open);
        canvas.drawLine(a, b, paint);
        // Scales: a small chevron across every other joint
        final d = a - b;
        if (i.isEven && d.distance > 0) {
          final side = Offset(-d.dy, d.dx) / d.distance * (0.5 + 3 * body);
          paint
            ..strokeWidth = 0.8
            ..color = lilac.withValues(alpha: 0.6 * body * open);
          canvas.drawLine(a, b + side, paint);
          canvas.drawLine(a, b - side, paint);
        }
      }
      canvas.drawCircle(spine(head), 4, Paint()
        ..color = lilac.withValues(alpha: open)
        ..maskFilter = const MaskFilter.blur(BlurStyle.solid, 8));
    }
  }

  @override
  bool shouldRepaint(SerpentWaves old) => true;
}
