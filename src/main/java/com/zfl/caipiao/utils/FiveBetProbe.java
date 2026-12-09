package com.zfl.caipiao.utils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 走最近 500 期，比较多种 5 注直选。只使用开奖之前的数据。
 */
public final class FiveBetProbe {

    private static final int TAKE = 5;
    private static final int EVAL = 500;

    private FiveBetProbe() {
    }

    public static void main(String[] args) throws Exception {
        int[][] digits = load(args[0]);
        String name = args.length > 1 ? args[1] : "游戏";
        if (args.length > 2 && "five".equals(args[2])) {
            checkFive(name, digits, "pl3".equals(name) || name.contains("排"));
            return;
        }
        if (args.length > 2 && "fivebias".equals(args[2])) {
            walkFiveBias(name, digits, "pl3".equals(name) || name.contains("排"));
            return;
        }
        boolean algo = args.length > 2 && "algo".equals(args[2]);
        int n = digits.length;
        int start = Math.max(80, n - EVAL);
        List<Named> methods = new ArrayList<>();
        for (int w : new int[]{15, 30, 60, 100, 200, 400, 100000}) {
            int window = w;
            methods.add(new Named("全号频" + label(w), (d, end) -> byCode(d, end, window, 1)));
        }
        for (double decay : new double[]{0.90, 0.96, 0.98}) {
            double dec = decay;
            methods.add(new Named(String.format(Locale.ROOT, "全号衰减%.2f", dec),
                    (d, end) -> byCode(d, end, 100000, dec)));
        }
        for (int w : new int[]{20, 40, 80, 150, 300}) {
            int window = w;
            methods.add(new Named("位热" + w, (d, end) -> byPos(d, end, window, 1)));
            methods.add(new Named("位热衰减" + w, (d, end) -> byPos(d, end, window, 0.94)));
        }
        for (int w : new int[]{40, 80, 160}) {
            int window = w;
            methods.add(new Named("位转移" + w, (d, end) -> byMarkovPos(d, end, window)));
        }
        methods.add(new Named("号转移全史", (d, end) -> byMarkovCode(d, end, 100000)));
        methods.add(new Named("号转移200", (d, end) -> byMarkovCode(d, end, 200)));
        for (int w : new int[]{60, 200, 400, 100000}) {
            int window = w;
            methods.add(new Named("组覆盖" + label(w), (d, end) -> byGroup(d, end, window)));
        }
        methods.add(new Named("近5重号", FiveBetProbe::lastDistinct));
        methods.add(new Named("上期邻号", FiveBetProbe::neighbors));
        methods.add(new Named("和值带", FiveBetProbe::sumBand));
        if (algo) {
            Flow1000Ranker.bindHistory(digits);
            int nAlgo = Flow1000Ranker.algoCount();
            for (int a = 0; a < nAlgo; a++) {
                int id = a;
                methods.add(new Named("前5·" + Flow1000Ranker.algoName(id),
                        (d, end) -> head(Flow1000Ranker.algoAt(id, d, end))));
            }
            methods.add(new Named("19法共识", FiveBetProbe::consensus));
        }
        int m = methods.size();
        int eval = n - start;
        int[][][] picked = new int[m][eval][TAKE];
        long t0 = System.currentTimeMillis();
        for (int i = 0; i < m; i++) {
            for (int t = start; t < n; t++) {
                int[] bets = methods.get(i).pick.pick(digits, t);
                picked[i][t - start] = bets == null ? new int[TAKE] : bets;
            }
            if (algo && (i % 5 == 4 || i == m - 1)) {
                System.out.println(name + " 方法 " + (i + 1) + "/" + m
                        + " " + (System.currentTimeMillis() - t0) + "ms");
            }
        }
        String[] biasBases = {"全号频60", "位热80", "位热衰减40", "全号频全史", "位热150"};
        List<int[][]> extra = new ArrayList<>();
        List<String> extraNames = new ArrayList<>();
        for (String baseName : biasBases) {
            int base = indexOf(methods, baseName);
            if (base < 0) {
                continue;
            }
            int[][] shifted = new int[eval][TAKE];
            for (int i = 0; i < eval; i++) {
                shifted[i] = shift(picked[base][i], biasAt(picked[base], digits, start, i));
            }
            extra.add(shifted);
            extraNames.add(baseName + "+同向偏差");
        }
        int[][][] all = Arrays.copyOf(picked, m + extra.size());
        for (int i = 0; i < extra.size(); i++) {
            all[m + i] = extra.get(i);
            methods.add(new Named(extraNames.get(i), null));
        }
        picked = all;
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < methods.size(); i++) {
            rows.add(score(methods.get(i).name, picked[i], digits, start));
        }
        rows.add(scoreSwitch(methods, picked, digits, start, 15));
        rows.add(scoreSwitch(methods, picked, digits, start, 40));
        rows.sort(Comparator.comparingInt((Row r) -> r.zx).reversed()
                .thenComparing(Comparator.comparingInt((Row r) -> r.group).reversed())
                .thenComparing(Comparator.comparingInt((Row r) -> r.z15).reversed())
                .thenComparing(Comparator.comparingInt((Row r) -> r.z5).reversed()));
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(" 评估").append(eval).append("期 5注\n");
        for (Row row : rows) {
            sb.append(String.format(Locale.ROOT,
                    "%s 直选=%d 组选=%d 近15直=%d 近5直=%d%n",
                    row.name, row.zx, row.group, row.z15, row.z5));
        }
        System.out.print(sb);
        if (args.length > 3) {
            Files.writeString(Path.of(args[3]), sb, StandardCharsets.UTF_8);
        }
    }

    private static String label(int w) {
        return w > 10000 ? "全史" : Integer.toString(w);
    }

    private static int indexOf(List<Named> methods, String name) {
        for (int i = 0; i < methods.size(); i++) {
            if (methods.get(i).name.equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private static int[] biasAt(int[][] series, int[][] digits, int start, int at) {
        int from = Math.max(0, at - 15);
        int n = at - from;
        if (n < 4) {
            return new int[]{0, 0, 0};
        }
        int[][] err = new int[n][3];
        int miss = 0;
        for (int i = from; i < at; i++) {
            int draw = code(digits[start + i]);
            int[] e = closest(series[i], draw);
            err[i - from] = e;
            if (e[0] != 0 || e[1] != 0 || e[2] != 0) {
                miss++;
            }
        }
        double missRate = miss / (double) n;
        int[] bias = new int[3];
        if (missRate <= 0) {
            return bias;
        }
        int recent = Math.max(0, n - 5);
        for (int p = 0; p < 3; p++) {
            bias[p] = agreed(err, missRate >= 0.8 ? recent : 0, p, missRate);
        }
        return bias;
    }

    private static int agreed(int[][] err, int from, int pos, double missRate) {
        int posN = 0;
        int negN = 0;
        int count = 0;
        int[] values = new int[err.length];
        for (int i = from; i < err.length; i++) {
            int e = err[i][pos];
            if (e > 0) {
                posN++;
            } else if (e < 0) {
                negN++;
            }
            values[count++] = e;
        }
        int need = Math.max(2, (int) Math.ceil(count * missRate * 0.5));
        if (posN < need && negN < need) {
            return 0;
        }
        if (posN > 0 && negN > 0 && Math.min(posN, negN) * 2 >= Math.max(posN, negN)) {
            return 0;
        }
        int[] same = new int[count];
        int m = 0;
        boolean positive = posN >= negN;
        for (int i = 0; i < count; i++) {
            if (values[i] == 0 || (values[i] > 0) == positive) {
                same[m++] = values[i];
            }
        }
        if (m == 0) {
            return 0;
        }
        Arrays.sort(same, 0, m);
        return same[m / 2];
    }

    private static int[] closest(int[] bets, int draw) {
        int best = Integer.MAX_VALUE;
        int[] err = new int[]{0, 0, 0};
        int da = draw / 100;
        int db = (draw / 10) % 10;
        int dc = draw % 10;
        if (bets == null) {
            return err;
        }
        for (int id : bets) {
            int ea = circ(da - id / 100);
            int eb = circ(db - (id / 10) % 10);
            int ec = circ(dc - id % 10);
            int dist = Math.abs(ea) + Math.abs(eb) + Math.abs(ec);
            if (dist < best) {
                best = dist;
                err[0] = ea;
                err[1] = eb;
                err[2] = ec;
            }
        }
        return err;
    }

    private static int circ(int d) {
        int x = d % 10;
        if (x > 5) {
            x -= 10;
        }
        if (x < -5) {
            x += 10;
        }
        return x;
    }

    private static int[] shift(int[] bets, int[] bias) {
        int[] out = new int[TAKE];
        boolean[] used = new boolean[1000];
        int f = 0;
        if (bets != null) {
            for (int id : bets) {
                if (f >= TAKE) {
                    break;
                }
                int nid = mod(id / 100 + bias[0]) * 100
                        + mod((id / 10) % 10 + bias[1]) * 10
                        + mod(id % 10 + bias[2]);
                if (!used[nid]) {
                    used[nid] = true;
                    out[f++] = nid;
                }
            }
            for (int id : bets) {
                if (f >= TAKE) {
                    break;
                }
                if (!used[id]) {
                    used[id] = true;
                    out[f++] = id;
                }
            }
        }
        return out;
    }

    private static int mod(int d) {
        int x = d % 10;
        return x < 0 ? x + 10 : x;
    }

    private static Row scoreSwitch(List<Named> methods, int[][][] picked, int[][] digits, int start, int window) {
        int eval = picked[0].length;
        int[][] series = new int[eval][TAKE];
        int m = Math.min(methods.size(), picked.length);
        for (int i = 0; i < eval; i++) {
            int best = 0;
            int bestH = -1;
            int from = Math.max(0, i - window);
            for (int a = 0; a < m; a++) {
                int h = 0;
                for (int j = from; j < i; j++) {
                    if (direct(picked[a][j], code(digits[start + j]))) {
                        h++;
                    }
                }
                if (h > bestH) {
                    bestH = h;
                    best = a;
                }
            }
            series[i] = picked[best][i];
        }
        return score("换近" + window + "最好", series, digits, start);
    }

    private static void walkFiveBias(String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int start = Math.max(80, n - EVAL);
        int warm = 15;
        int[][] raw = new int[n][];
        for (int t = start - warm; t < n; t++) {
            raw[t] = Flow1000Ranker.fiveBets(Arrays.copyOf(digits, t), pl3);
        }
        int[][] err = new int[n][3];
        for (int t = start - warm; t < n; t++) {
            err[t] = closest(raw[t], code(digits[t]));
        }
        reportBias(name, "原5注", raw, null, digits, start);
        reportRule(name, "同向15看5", err, raw, digits, start, 15, true);
        reportRule(name, "同向5", err, raw, digits, start, 5, false);
        reportRule(name, "同向8", err, raw, digits, start, 8, false);
        reportRule(name, "同向10", err, raw, digits, start, 10, false);
        reportRule(name, "同向15", err, raw, digits, start, 15, false);
        reportMedian(name, "中位5限2", err, raw, digits, start, 5, 2);
        reportMedian(name, "中位8限2", err, raw, digits, start, 8, 2);
        reportLoop(name, "回看已发5", raw, digits, start, pl3);
    }

    private static void reportRule(String name, String label, int[][] err, int[][] raw,
                                   int[][] digits, int start, int window, boolean shrinkWhenMiss) {
        int n = digits.length;
        int[][] issued = new int[n][];
        for (int t = start; t < n; t++) {
            int from = Math.max(0, t - window);
            int[] bias = ruleBias(err, from, t, shrinkWhenMiss);
            issued[t] = shiftFive(raw[t], bias);
        }
        reportBias(name, label, issued, null, digits, start);
    }

    private static void reportMedian(String name, String label, int[][] err, int[][] raw,
                                     int[][] digits, int start, int window, int cap) {
        int n = digits.length;
        int[][] issued = new int[n][];
        for (int t = start; t < n; t++) {
            int from = Math.max(0, t - window);
            int[] bias = new int[3];
            for (int p = 0; p < 3; p++) {
                int[] vals = new int[t - from];
                for (int i = from; i < t; i++) {
                    vals[i - from] = err[i][p];
                }
                Arrays.sort(vals);
                int med = vals.length == 0 ? 0 : vals[vals.length / 2];
                if (med > cap) {
                    med = cap;
                } else if (med < -cap) {
                    med = -cap;
                }
                bias[p] = med;
            }
            issued[t] = shiftFive(raw[t], bias);
        }
        reportBias(name, label, issued, null, digits, start);
    }

    /** 偏差按已经发出的 5 注和开奖比，不是按平移前的原号。 */
    private static void reportLoop(String name, String label, int[][] raw, int[][] digits, int start, boolean pl3) {
        int n = digits.length;
        int[][] issued = new int[n][];
        int[][] err = new int[n][3];
        for (int t = start - 15; t < start; t++) {
            issued[t] = raw[t];
            err[t] = closest(issued[t], code(digits[t]));
        }
        for (int t = start; t < n; t++) {
            int[] bias = ruleBias(err, Math.max(0, t - 15), t, true);
            issued[t] = shiftFive(raw[t], bias);
            err[t] = closest(issued[t], code(digits[t]));
        }
        reportBias(name, label, issued, null, digits, start);
        if (pl3 || true) {
            int[] nextBias = ruleBias(err, Math.max(0, n - 15), n, true);
            System.out.println(name + " " + label + " 下一期偏差 "
                    + nextBias[0] + "," + nextBias[1] + "," + nextBias[2]);
        }
    }

    private static int[] ruleBias(int[][] err, int from, int to, boolean shrinkWhenMiss) {
        int n = to - from;
        if (n <= 0) {
            return new int[]{0, 0, 0};
        }
        int miss = 0;
        int miss5 = 0;
        int from5 = Math.max(from, to - 5);
        for (int i = from; i < to; i++) {
            boolean bad = err[i][0] != 0 || err[i][1] != 0 || err[i][2] != 0;
            if (bad) {
                miss++;
                if (i >= from5) {
                    miss5++;
                }
            }
        }
        double missRate = Math.max(miss / (double) n, (to - from5) == 0 ? 0 : miss5 / (double) (to - from5));
        int useFrom = from;
        if (shrinkWhenMiss && missRate >= 0.8) {
            useFrom = from5;
        }
        int[] bias = new int[3];
        if (missRate <= 0) {
            return bias;
        }
        for (int p = 0; p < 3; p++) {
            bias[p] = agreedSlice(err, useFrom, to, p, missRate);
        }
        return bias;
    }

    private static int agreedSlice(int[][] err, int from, int to, int pos, double missRate) {
        int posN = 0;
        int negN = 0;
        int count = to - from;
        int[] values = new int[count];
        for (int i = from; i < to; i++) {
            int e = err[i][pos];
            if (e > 0) {
                posN++;
            } else if (e < 0) {
                negN++;
            }
            values[i - from] = e;
        }
        int need = Math.max(2, (int) Math.ceil(count * missRate * 0.5));
        if (posN < need && negN < need) {
            return 0;
        }
        if (posN > 0 && negN > 0 && Math.min(posN, negN) * 2 >= Math.max(posN, negN)) {
            return 0;
        }
        int[] same = new int[count];
        int m = 0;
        boolean positive = posN >= negN;
        for (int i = 0; i < count; i++) {
            if (values[i] == 0 || (values[i] > 0) == positive) {
                same[m++] = values[i];
            }
        }
        if (m == 0) {
            return 0;
        }
        Arrays.sort(same, 0, m);
        return same[m / 2];
    }

    private static int[] shiftFive(int[] bets, int[] bias) {
        if (bets == null) {
            return new int[0];
        }
        if (bias[0] == 0 && bias[1] == 0 && bias[2] == 0) {
            return bets;
        }
        int[] out = new int[TAKE];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int id : bets) {
            if (f >= TAKE) {
                break;
            }
            int nid = mod(id / 100 + bias[0]) * 100 + mod((id / 10) % 10 + bias[1]) * 10 + mod(id % 10 + bias[2]);
            if (!used[nid]) {
                used[nid] = true;
                out[f++] = nid;
            }
        }
        for (int id : bets) {
            if (f >= TAKE) {
                break;
            }
            if (id >= 0 && id < 1000 && !used[id]) {
                used[id] = true;
                out[f++] = id;
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static void reportBias(String name, String label, int[][] series, int[][] ignored,
                                   int[][] digits, int start) {
        int zx = 0;
        int group = 0;
        int z15 = 0;
        int z5 = 0;
        int n = digits.length;
        int scored = 0;
        for (int t = start; t < n; t++) {
            int draw = code(digits[t]);
            boolean hit = direct(series[t], draw);
            if (hit) {
                zx++;
                if (t >= n - 15) {
                    z15++;
                }
                if (t >= n - 5) {
                    z5++;
                }
            } else if (grouped(series[t], draw)) {
                group++;
            }
            scored++;
        }
        System.out.println(String.format(Locale.ROOT, "%s %s 直选=%d 组选=%d 近15直=%d 近5直=%d 期=%d",
                name, label, zx, group, z15, z5, scored));
    }

    private static void checkFive(String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int start = Math.max(80, n - EVAL);
        int zx = 0;
        int group = 0;
        int z15 = 0;
        int z5 = 0;
        int scored = 0;
        for (int t = start; t < n; t++) {
            int[] bets = Flow1000Ranker.fiveBets(Arrays.copyOf(digits, t), pl3);
            int draw = code(digits[t]);
            boolean hit = direct(bets, draw);
            if (hit) {
                zx++;
                if (t >= n - 15) {
                    z15++;
                }
                if (t >= n - 5) {
                    z5++;
                }
            } else if (grouped(bets, draw)) {
                group++;
            }
            scored++;
            if (t >= n - 6) {
                System.out.println(t + " " + Flow1000Ranker.csv(bets) + " draw=" + String.format(Locale.ROOT, "%03d", draw));
            }
        }
        System.out.println(name + " five 直选=" + zx + " 组选=" + group + " 近15直=" + z15 + " 近5直=" + z5 + " 期=" + scored);
    }

    private static Row score(String name, int[][] series, int[][] digits, int start) {
        Row row = new Row(name);
        int n = series.length;
        for (int i = 0; i < n; i++) {
            int draw = code(digits[start + i]);
            boolean zx = direct(series[i], draw);
            if (zx) {
                row.zx++;
                if (i >= n - 15) {
                    row.z15++;
                }
                if (i >= n - 5) {
                    row.z5++;
                }
            } else if (grouped(series[i], draw)) {
                row.group++;
            }
        }
        return row;
    }

    private static int[] byCode(int[][] digits, int end, int window, double decay) {
        double[] score = new double[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        int from = Math.max(0, end - window);
        for (int t = from; t < end; t++) {
            int id = code(digits[t]);
            double w = decay == 1 ? 1 : Math.pow(decay, end - 1 - t);
            score[id] += w;
            seen[id] = t;
        }
        return top(score, seen, TAKE);
    }

    private static int[] byPos(int[][] digits, int end, int window, double decay) {
        double[][] pos = new double[3][10];
        int from = Math.max(0, end - window);
        for (int t = from; t < end; t++) {
            double w = decay == 1 ? 1 : Math.pow(decay, end - 1 - t);
            for (int p = 0; p < 3; p++) {
                pos[p][digits[t][p]] += w;
            }
        }
        double[] score = new double[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        for (int t = from; t < end; t++) {
            seen[code(digits[t])] = t;
        }
        for (int a = 0; a < 10; a++) {
            for (int b = 0; b < 10; b++) {
                for (int c = 0; c < 10; c++) {
                    score[a * 100 + b * 10 + c] = pos[0][a] + pos[1][b] + pos[2][c];
                }
            }
        }
        return top(score, seen, TAKE);
    }

    private static int[] byMarkovPos(int[][] digits, int end, int window) {
        if (end < 2) {
            return byPos(digits, end, window, 1);
        }
        double[][] pos = new double[3][10];
        int from = Math.max(1, end - window);
        for (int p = 0; p < 3; p++) {
            int prev = digits[end - 1][p];
            for (int t = from; t < end; t++) {
                if (digits[t - 1][p] == prev) {
                    pos[p][digits[t][p]]++;
                }
            }
            if (sum(pos[p]) == 0) {
                for (int t = from; t < end; t++) {
                    pos[p][digits[t][p]]++;
                }
            }
        }
        double[] score = new double[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        for (int a = 0; a < 10; a++) {
            for (int b = 0; b < 10; b++) {
                for (int c = 0; c < 10; c++) {
                    score[a * 100 + b * 10 + c] = pos[0][a] + pos[1][b] + pos[2][c];
                }
            }
        }
        return top(score, seen, TAKE);
    }

    private static int[] byMarkovCode(int[][] digits, int end, int window) {
        if (end < 2) {
            return byCode(digits, end, window, 1);
        }
        int prev = code(digits[end - 1]);
        double[] score = new double[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        int from = Math.max(1, end - window);
        for (int t = from; t < end; t++) {
            if (code(digits[t - 1]) == prev) {
                int id = code(digits[t]);
                score[id]++;
                seen[id] = t;
            }
        }
        int[] out = top(score, seen, TAKE);
        if (score[out[TAKE - 1]] > 0) {
            return out;
        }
        int[] fill = byCode(digits, end, window, 1);
        boolean[] used = new boolean[1000];
        int f = 0;
        int[] mixed = new int[TAKE];
        for (int id : out) {
            if (f >= TAKE || score[id] <= 0 || used[id]) {
                continue;
            }
            used[id] = true;
            mixed[f++] = id;
        }
        for (int id : fill) {
            if (f >= TAKE) {
                break;
            }
            if (!used[id]) {
                used[id] = true;
                mixed[f++] = id;
            }
        }
        return mixed;
    }

    /** 每个数字组合只留历史上最常开出的那一个顺序，取出现最多的 5 个组合。 */
    private static int[] byGroup(int[][] digits, int end, int window) {
        int[] exact = new int[1000];
        int[] bestId = new int[1000];
        Arrays.fill(bestId, -1);
        int[] bestCnt = new int[1000];
        int from = Math.max(0, end - window);
        for (int t = from; t < end; t++) {
            int id = code(digits[t]);
            int g = canon(id);
            exact[g]++;
            int c = ++bestCnt[id];
            if (bestId[g] < 0 || c > bestCnt[bestId[g]]) {
                bestId[g] = id;
            }
        }
        int[] out = new int[TAKE];
        boolean[] used = new boolean[1000];
        for (int k = 0; k < TAKE; k++) {
            int best = -1;
            for (int g = 0; g < 1000; g++) {
                if (exact[g] == 0 || used[g]) {
                    continue;
                }
                if (best < 0 || exact[g] > exact[best] || (exact[g] == exact[best] && bestId[g] > bestId[best])) {
                    best = g;
                }
            }
            if (best < 0) {
                break;
            }
            used[best] = true;
            out[k] = bestId[best];
        }
        return out;
    }

    private static int[] lastDistinct(int[][] digits, int end) {
        int[] out = new int[TAKE];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int t = end - 1; t >= 0 && f < TAKE; t--) {
            int id = code(digits[t]);
            if (!used[id]) {
                used[id] = true;
                out[f++] = id;
            }
        }
        return out;
    }

    private static int[] neighbors(int[][] digits, int end) {
        if (end < 1) {
            return byCode(digits, end, 60, 1);
        }
        int[] last = digits[end - 1];
        double[] score = new double[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        int from = Math.max(0, end - 80);
        for (int t = from; t < end; t++) {
            seen[code(digits[t])] = t;
            score[code(digits[t])]++;
        }
        double[] local = new double[1000];
        Arrays.fill(local, -1);
        for (int da = -1; da <= 1; da++) {
            for (int db = -1; db <= 1; db++) {
                for (int dc = -1; dc <= 1; dc++) {
                    if (da == 0 && db == 0 && dc == 0) {
                        continue;
                    }
                    int id = mod(last[0] + da) * 100 + mod(last[1] + db) * 10 + mod(last[2] + dc);
                    local[id] = score[id] * 10 - (Math.abs(da) + Math.abs(db) + Math.abs(dc));
                }
            }
        }
        return top(local, seen, TAKE);
    }

    private static int[] sumBand(int[][] digits, int end) {
        if (end < 1) {
            return byCode(digits, end, 60, 1);
        }
        int target = digits[end - 1][0] + digits[end - 1][1] + digits[end - 1][2];
        double[] score = new double[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        int from = Math.max(0, end - 200);
        for (int t = from; t < end; t++) {
            int id = code(digits[t]);
            int sum = digits[t][0] + digits[t][1] + digits[t][2];
            if (Math.abs(sum - target) <= 1) {
                score[id]++;
                seen[id] = t;
            }
        }
        int[] out = top(score, seen, TAKE);
        if (score[out[0]] > 0) {
            return out;
        }
        return byCode(digits, end, 60, 1);
    }

    private static int[] consensus(int[][] digits, int end) {
        int[] cnt = new int[1000];
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        int nAlgo = Flow1000Ranker.algoCount();
        for (int a = 0; a < nAlgo; a++) {
            int[] bets = Flow1000Ranker.algoAt(a, digits, end);
            if (bets == null) {
                continue;
            }
            for (int id : bets) {
                if (id >= 0 && id < 1000) {
                    cnt[id]++;
                }
            }
        }
        double[] score = new double[1000];
        for (int i = 0; i < 1000; i++) {
            score[i] = cnt[i];
        }
        return top(score, seen, TAKE);
    }

    private static int[] head(int[] bets) {
        int[] out = new int[TAKE];
        if (bets == null) {
            return out;
        }
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int id : bets) {
            if (f >= TAKE || id < 0 || id > 999 || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
        }
        return out;
    }

    private static int[] top(double[] score, int[] seen, int take) {
        int[] out = new int[take];
        boolean[] used = new boolean[1000];
        for (int k = 0; k < take; k++) {
            int best = 0;
            for (int i = 1; i < 1000; i++) {
                if (used[i]) {
                    continue;
                }
                if (used[best] || score[i] > score[best] || (score[i] == score[best] && seen[i] > seen[best])) {
                    best = i;
                }
            }
            used[best] = true;
            out[k] = best;
        }
        return out;
    }

    private static boolean direct(int[] bets, int draw) {
        if (bets == null) {
            return false;
        }
        for (int id : bets) {
            if (id == draw) {
                return true;
            }
        }
        return false;
    }

    private static boolean grouped(int[] bets, int draw) {
        int g = canon(draw);
        if (bets == null) {
            return false;
        }
        for (int id : bets) {
            if (id != draw && canon(id) == g) {
                return true;
            }
        }
        return false;
    }

    private static int canon(int id) {
        int[] d = new int[]{id / 100, (id / 10) % 10, id % 10};
        Arrays.sort(d);
        return d[0] * 100 + d[1] * 10 + d[2];
    }

    private static int code(int[] row) {
        return row[0] * 100 + row[1] * 10 + row[2];
    }

    private static double sum(double[] v) {
        double s = 0;
        for (double x : v) {
            s += x;
        }
        return s;
    }

    private static int[][] load(String file) throws Exception {
        List<int[]> rows = new ArrayList<>();
        for (String raw : Files.readString(Path.of(file)).split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) < '0' || line.charAt(0) > '9') {
                continue;
            }
            String[] tokens = line.split("[\\s,\\t]+");
            if (tokens.length < 5 || !tokens[0].matches("\\d{5,8}")) {
                continue;
            }
            rows.add(new int[]{tokens[2].charAt(0) - '0', tokens[3].charAt(0) - '0', tokens[4].charAt(0) - '0'});
        }
        return rows.toArray(int[][]::new);
    }

    @FunctionalInterface
    private interface Pick {
        int[] pick(int[][] digits, int end);
    }

    private static final class Named {
        final String name;
        final Pick pick;

        Named(String name, Pick pick) {
            this.name = name;
            this.pick = pick;
        }
    }

    private static final class Row {
        final String name;
        int zx;
        int group;
        int z15;
        int z5;

        Row(String name) {
            this.name = name;
        }
    }
}
