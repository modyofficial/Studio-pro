import 'dart:math';
import 'package:flutter/material.dart';

/// Spiral mesh orb. [color] follows the song, [bpm] drives the pulse.
class NeonOrb extends StatefulWidget {
  const NeonOrb({super.key, this.color = const Color(0xFF00E5FF), this.bpm = 100, this.size = 320});
  final Color color;
  final double bpm, size;
  @override
  State<NeonOrb> createState() => _NeonOrbState();
}

class _NeonOrbState extends State<NeonOrb> with SingleTickerProviderStateMixin {
  late final AnimationController clock =
      AnimationController.unbounded(vsync: this)
        ..animateTo(100000, duration: const Duration(seconds: 100000));
  @override
  void dispose() {
    clock.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => RepaintBoundary(
      child: CustomPaint(size: Size.square(widget.size), painter: _OrbPainter(clock, widget.color, widget.bpm)));
}

class _OrbPainter extends CustomPainter {
  _OrbPainter(this.clock, this.color, this.bpm) : super(repaint: clock);
  final Animation<double> clock;
  final Color color;
  final double bpm;

  @override
  void paint(Canvas canvas, Size size) {
    final t = clock.value;
    final beat = exp(-4 * ((t * bpm / 60) % 1));
    final c = size.center(Offset.zero);
    final r = size.width * 0.36 * (1 + 0.08 * beat);
    canvas.drawCircle(c, r * 1.4, Paint()
      ..shader = RadialGradient(colors: [color.withValues(alpha: 0.4), Colors.transparent])
          .createShader(Rect.fromCircle(center: c, radius: r * 1.4)));

    final line = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 0.9
      ..blendMode = BlendMode.plus
      ..shader = SweepGradient(
        colors: [color, const Color(0xFFFF2BD6), const Color(0xFFFF7A1A), color],
        transform: GradientRotation(t * 0.4),
      ).createShader(Rect.fromCircle(center: c, radius: r));
    final glow = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 4
      ..shader = line.shader
      ..maskFilter = const MaskFilter.blur(BlurStyle.normal, 6);

    // Two families of spirals crossing each other
    for (final twist in [2.5, -2.5]) {
      for (var k = 0; k < 72; k++) {
        final path = Path();
        for (var i = 0; i <= 90; i++) {
          final v = i / 90 * pi;
          final a = k / 72 * 2 * pi + v * twist + t * 0.35;
          final d = 1 + (0.09 + 0.08 * beat) * sin(5 * v + t * 2) * sin(3 * a - t);
          final x = sin(v) * cos(a) * d;
          final y = cos(v) * d;
          final z = sin(v) * sin(a) * d;
          final tilt = 0.45;
          final p = c + Offset(x, y * cos(tilt) - z * sin(tilt)) * r;
          i == 0 ? path.moveTo(p.dx, p.dy) : path.lineTo(p.dx, p.dy);
        }
        if (k % 18 == 0) canvas.drawPath(path, glow);
        canvas.drawPath(path, line);
      }
    }
  }

  @override
  bool shouldRepaint(_OrbPainter old) => old.color != color || old.bpm != bpm;
}
