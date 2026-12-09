package com.zfl.caipiao.utils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 对比现行 50 注和动态偏差之后，近 5、近 15、近 500 期的直选。 */
public final class RecentBiasWalk {

    private RecentBiasWalk() {
    }

    public static void main(String[] args) throws Exception {
        String file = args[0];
        boolean pl3 = "pl3".equals(args[1]);
        boolean bias = args.length > 2 && "bias".equals(args[2]);
        int[][] digits = load(file);
        Flow1000Ranker.bindHistory(digits);
        Flow1000Ranker.setDynamicBias(bias);
        int n = digits.length;
        int eval = 500;
        int start = n - eval;
        int[] prev = null;
        int zx = 0;
        int group = 0;
        int plusZx = 0;
        int z5 = 0;
        int z15 = 0;
        int scored = 0;
        long t0 = System.currentTimeMillis();
        for (int t = start - 1; t < n; t++) {
            int[] bets = Flow1000Ranker.sanmaAt(digits, t, pl3);
            if (prev != null) {
                int draw = digits[t][0] * 100 + digits[t][1] * 10 + digits[t][2];
                boolean direct = has(bets, draw);
                boolean grouped = !direct && hasGroup(bets, draw);
                if (direct) {
                    zx++;
                }
                if (grouped) {
                    group++;
                }
                if (has(prev, draw) || direct) {
                    plusZx++;
                }
                scored++;
                if (direct && scored > eval - 5) {
                    z5++;
                }
                if (direct && scored > eval - 15) {
                    z15++;
                }
            }
            prev = bets;
            int done = t - (start - 1);
            if (done % 100 == 0 || t == n - 1) {
                System.out.println((pl3 ? "排列三" : "3D") + (bias ? " 偏差" : " 现行")
                        + " " + done + "/" + (eval + 1)
                        + " 直" + zx + " 近15直" + z15 + " 近5直" + z5
                        + " " + (System.currentTimeMillis() - t0) + "ms");
            }
        }
        String line = String.format(Locale.ROOT,
                "%s %s 500直选=%d 组选=%d 加前期直选=%d 近15直选=%d/15 近5直选=%d/5%n",
                pl3 ? "排列三" : "福彩3D", bias ? "动态偏差" : "现行",
                zx, group, plusZx, z15, z5);
        System.out.print(line);
        if (args.length > 3) {
            Files.writeString(Path.of(args[3]), line, StandardCharsets.UTF_8);
        }
    }

    private static boolean has(int[] bets, int draw) {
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

    private static boolean hasGroup(int[] bets, int draw) {
        int g = canon(draw);
        if (bets == null) {
            return false;
        }
        for (int id : bets) {
            if (canon(id) == g) {
                return true;
            }
        }
        return false;
    }

    private static int canon(int id) {
        int a = id / 100;
        int b = (id / 10) % 10;
        int c = id % 10;
        if (a > b) {
            int t = a;
            a = b;
            b = t;
        }
        if (b > c) {
            int t = b;
            b = c;
            c = t;
        }
        if (a > b) {
            int t = a;
            a = b;
            b = t;
        }
        return a * 100 + b * 10 + c;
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
