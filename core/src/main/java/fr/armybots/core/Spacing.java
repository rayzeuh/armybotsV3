package fr.armybots.core;

import java.util.List;
import java.util.Random;

/** Balade : au plus 3 bots (soi compris) dans un rayon de 5 blocs. Les points sont des tableaux {x, z}. */
public final class Spacing {
    private Spacing() {}

    private static final double WATCH = 7.5;

    /** Direction unitaire à suivre, ou null pour rester sur place. */
    public static double[] steer(double x, double z, List<double[]> others, double[] dest) {
        double ax = 0, az = 0;
        int near = 0;
        for (double[] o : others) {
            double dx = x - o[0], dz = z - o[1], d = Math.hypot(dx, dz);
            if (d >= WATCH) continue;
            near++;
            if (d < .01) { dx = 1; d = 1; }
            double w = (WATCH - d) / WATCH;
            ax += dx / d * w;
            az += dz / d * w;
        }
        double tx = dest[0] - x, tz = dest[1] - z, t = Math.hypot(tx, tz);
        double vx = t > 1 ? tx / t : 0, vz = t > 1 ? tz / t : 0;
        if (near >= 2) { vx = ax * 4 + vx * .2; vz = az * 4 + vz * .2; } // trop de monde : on s'écarte
        else { vx += ax; vz += az; }
        double len = Math.hypot(vx, vz);
        return len < .15 ? null : new double[] {vx / len, vz / len};
    }

    /** Destination au hasard, loin des destinations des autres. */
    public static double[] destination(Random r, double cx, double cz, double radius, List<double[]> taken) {
        double[] best = null;
        double bestGap = -1;
        for (int i = 0; i < 12; i++) {
            double a = r.nextDouble() * Math.PI * 2, d = radius * Math.sqrt(r.nextDouble());
            double[] p = {cx + Math.cos(a) * d, cz + Math.sin(a) * d};
            double gap = 99;
            for (double[] o : taken) gap = Math.min(gap, Math.hypot(p[0] - o[0], p[1] - o[1]));
            if (gap > bestGap) { bestGap = gap; best = p; }
            if (gap > 9) break;
        }
        return best;
    }

    public static double radius(int bots) { return Math.max(20, 5.5 * Math.sqrt(bots)); }
}
