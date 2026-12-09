package com.zfl.caipiao.utils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 看哪种“按近期命中换方法”能提高近 5、近 15 期直选。 */
public final class AlgoSwitchProbe {

    private AlgoSwitchProbe() {
    }

    public static void main(String[] args) throws Exception {
        int[][] digits = load(args[0]);
        boolean[] report = new boolean[]{true};
        Flow1000Ranker.bindHistory(digits);
        int nAlgo = Flow1000Ranker.algoCount();
        int n = digits.length;
        int eval = 500;
        int start = n - eval;
        boolean[][] hit = new boolean[n][nAlgo];
        for (int t = Math.max(40, start - 15); t < n; t++) {
            int draw = digits[t][0] * 100 + digits[t][1] * 10 + digits[t][2];
            for (int a = 0; a < nAlgo; a++) {
                hit[t][a] = contains(Flow1000Ranker.algoAt(a, digits, t), draw);
            }
        }
        int[] z5 = new int[nAlgo];
        int[] z15 = new int[nAlgo];
        int[] z500 = new int[nAlgo];
        for (int a = 0; a < nAlgo; a++) {
            for (int t = start; t < n; t++) {
                if (!hit[t][a]) {
                    continue;
                }
                z500[a]++;
                if (t >= n - 15) {
                    z15[a]++;
                }
                if (t >= n - 5) {
                    z5[a]++;
                }
            }
            System.out.println(String.format(Locale.ROOT, "%s 500=%d 15=%d 5=%d",
                    Flow1000Ranker.algoName(a), z500[a], z15[a], z5[a]));
        }
        int u5 = 0;
        int u15 = 0;
        int u500 = 0;
        for (int t = start; t < n; t++) {
            boolean any = false;
            for (int a = 0; a < nAlgo; a++) {
                if (hit[t][a]) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                continue;
            }
            u500++;
            if (t >= n - 15) {
                u15++;
            }
            if (t >= n - 5) {
                u5++;
            }
        }
        System.out.println("19种方法并集 500=" + u500 + " 近15=" + u15 + " 近5=" + u5);
        scoreSwitch(hit, nAlgo, start, n, 5, "换近5最好");
        scoreSwitch(hit, nAlgo, start, n, 15, "换近15最好");
        if (report[0]) {
            System.out.println("期数 " + digits.length);
        }
    }

    private static void scoreSwitch(boolean[][] hit, int nAlgo, int start, int n, int window, String name) {
        int zx = 0;
        int z5 = 0;
        int z15 = 0;
        int scored = 0;
        for (int t = start; t < n; t++) {
            int best = 0;
            int bestH = -1;
            int from = Math.max(0, t - window);
            for (int a = 0; a < nAlgo; a++) {
                int h = 0;
                for (int i = from; i < t; i++) {
                    if (hit[i][a]) {
                        h++;
                    }
                }
                if (h > bestH) {
                    bestH = h;
                    best = a;
                }
            }
            if (hit[t][best]) {
                zx++;
                if (t >= n - 5) {
                    z5++;
                }
                if (t >= n - 15) {
                    z15++;
                }
            }
            scored++;
        }
        System.out.println(String.format(Locale.ROOT, "%s 500直选=%d/%d 近15=%d 近5=%d",
                name, zx, scored, z15, z5));
    }

    private static boolean contains(int[] bets, int draw) {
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
}
