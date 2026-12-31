package dev.profiler.core;

/** The little linear algebra the models need: symmetric eigen-decomposition (Jacobi) and helpers. */
public final class Linalg {
    private Linalg() {}

    /** Eigen-decomposition of a symmetric matrix. Returns values (descending) and vectors as columns of vecs. */
    public record Eigen(double[] values, double[][] vecs) {}

    public static Eigen symEigen(double[][] m) {
        int n = m.length;
        double[][] a = new double[n][];
        for (int i = 0; i < n; i++) a[i] = m[i].clone();
        double[][] v = new double[n][n];
        for (int i = 0; i < n; i++) v[i][i] = 1;
        for (int sweep = 0; sweep < 100; sweep++) {
            double off = 0;
            for (int p = 0; p < n; p++) for (int q = p + 1; q < n; q++) off += a[p][q] * a[p][q];
            if (off < 1e-22) break;
            for (int p = 0; p < n; p++) {
                for (int q = p + 1; q < n; q++) {
                    if (Math.abs(a[p][q]) < 1e-300) continue;
                    double theta = (a[q][q] - a[p][p]) / (2 * a[p][q]);
                    double t = Math.signum(theta) / (Math.abs(theta) + Math.sqrt(theta * theta + 1));
                    if (theta == 0) t = 1;
                    double c = 1 / Math.sqrt(t * t + 1), s = t * c;
                    for (int k = 0; k < n; k++) {
                        double akp = a[k][p], akq = a[k][q];
                        a[k][p] = c * akp - s * akq;
                        a[k][q] = s * akp + c * akq;
                    }
                    for (int k = 0; k < n; k++) {
                        double apk = a[p][k], aqk = a[q][k];
                        a[p][k] = c * apk - s * aqk;
                        a[q][k] = s * apk + c * aqk;
                    }
                    for (int k = 0; k < n; k++) {
                        double vkp = v[k][p], vkq = v[k][q];
                        v[k][p] = c * vkp - s * vkq;
                        v[k][q] = s * vkp + c * vkq;
                    }
                }
            }
        }
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        final double[][] fa = a;
        java.util.Arrays.sort(idx, (x, y) -> Double.compare(fa[y][y], fa[x][x]));
        double[] vals = new double[n];
        double[][] vecs = new double[n][n];
        for (int j = 0; j < n; j++) {
            vals[j] = a[idx[j]][idx[j]];
            for (int i = 0; i < n; i++) vecs[i][j] = v[i][idx[j]];
        }
        return new Eigen(vals, vecs);
    }

    public static double[][] mul(double[][] a, double[][] b) {
        int n = a.length, m = b[0].length, k = b.length;
        double[][] c = new double[n][m];
        for (int i = 0; i < n; i++)
            for (int l = 0; l < k; l++) {
                double x = a[i][l];
                if (x == 0) continue;
                for (int j = 0; j < m; j++) c[i][j] += x * b[l][j];
            }
        return c;
    }

    public static double[][] transpose(double[][] a) {
        double[][] t = new double[a[0].length][a.length];
        for (int i = 0; i < a.length; i++) for (int j = 0; j < a[0].length; j++) t[j][i] = a[i][j];
        return t;
    }

    /** y = P^T x for P (d x k). */
    public static double[] project(double[][] p, double[] x) {
        int k = p[0].length;
        double[] y = new double[k];
        for (int i = 0; i < x.length; i++) {
            double xi = x[i];
            for (int j = 0; j < k; j++) y[j] += p[i][j] * xi;
        }
        return y;
    }

    /** ln Gamma(x), x > 0 (Lanczos, ~1e-14). */
    public static double lnGamma(double x) {
        if (x < 0.5) return Math.log(Math.PI / Math.sin(Math.PI * x)) - lnGamma(1 - x);
        double[] g = {0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313, -176.61502916214059,
            12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7};
        x -= 1;
        double a = g[0], t = x + 7.5;
        for (int i = 1; i < 9; i++) a += g[i] / (x + i);
        return 0.5 * Math.log(2 * Math.PI) + (x + 0.5) * Math.log(t) - t + Math.log(a);
    }

    public static double sigmoid(double z) { return 1 / (1 + Math.exp(-z)); }

    /**
     * Plain L2-regularised logistic regression by Newton's method (small dimension). Rows of x without bias;
     * returns weights with the bias last.
     */
    public static double[] logistic(double[][] x, int[] y, double l2) {
        int n = x.length, d = x[0].length + 1;
        double[] w = new double[d];
        for (int it = 0; it < 50; it++) {
            double[] g = new double[d];
            double[][] h = new double[d][d];
            for (int i = 0; i < n; i++) {
                double z = w[d - 1];
                for (int j = 0; j < d - 1; j++) z += w[j] * x[i][j];
                double p = sigmoid(z), r = p - y[i], s = Math.max(p * (1 - p), 1e-9);
                for (int j = 0; j < d; j++) {
                    double xj = j == d - 1 ? 1 : x[i][j];
                    g[j] += r * xj;
                    for (int k = 0; k < d; k++) h[j][k] += s * xj * (k == d - 1 ? 1 : x[i][k]);
                }
            }
            for (int j = 0; j < d - 1; j++) { g[j] += l2 * w[j]; h[j][j] += l2; }
            h[d - 1][d - 1] += 1e-9;
            double[] step = solve(h, g);
            double mx = 0;
            for (int j = 0; j < d; j++) { w[j] -= step[j]; mx = Math.max(mx, Math.abs(step[j])); }
            if (mx < 1e-8) break;
        }
        return w;
    }

    /** Solves a x = b (Gaussian elimination with partial pivoting). */
    public static double[] solve(double[][] a0, double[] b0) {
        int n = b0.length;
        double[][] a = new double[n][];
        for (int i = 0; i < n; i++) a[i] = a0[i].clone();
        double[] b = b0.clone();
        for (int c = 0; c < n; c++) {
            int p = c;
            for (int r = c + 1; r < n; r++) if (Math.abs(a[r][c]) > Math.abs(a[p][c])) p = r;
            double[] t = a[c]; a[c] = a[p]; a[p] = t;
            double tb = b[c]; b[c] = b[p]; b[p] = tb;
            double piv = a[c][c];
            if (Math.abs(piv) < 1e-15) piv = 1e-15;
            for (int r = c + 1; r < n; r++) {
                double f = a[r][c] / piv;
                if (f == 0) continue;
                for (int k = c; k < n; k++) a[r][k] -= f * a[c][k];
                b[r] -= f * b[c];
            }
        }
        double[] x = new double[n];
        for (int r = n - 1; r >= 0; r--) {
            double s = b[r];
            for (int k = r + 1; k < n; k++) s -= a[r][k] * x[k];
            double piv = Math.abs(a[r][r]) < 1e-15 ? 1e-15 : a[r][r];
            x[r] = s / piv;
        }
        return x;
    }

    /** Area under the ROC curve for scores of positives vs negatives. */
    public static double auc(double[] pos, double[] neg) {
        double[] p = pos.clone(), q = neg.clone();
        java.util.Arrays.sort(p);
        java.util.Arrays.sort(q);
        double s = 0;
        int j = 0, k = 0;
        for (double v : p) {
            while (j < q.length && q[j] < v) j++;
            k = j;
            while (k < q.length && q[k] == v) k++;
            s += j + 0.5 * (k - j);
        }
        return s / ((double) p.length * q.length);
    }
}
