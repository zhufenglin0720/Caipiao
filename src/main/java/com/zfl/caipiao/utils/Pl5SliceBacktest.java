package com.zfl.caipiao.utils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 排列三当期 50 注并上上一期 50 注，分别对照排列五前三、中三、后三。
 * 组选不含直选。
 */
public final class Pl5SliceBacktest {

    private static final int EVAL = 500;
    private static final String[] SLICE = {"前三", "中三", "后三"};

    private Pl5SliceBacktest() {
    }

    public static void main(String[] args) throws Exception {
        String pl3File = args.length > 0 ? args[0] : "reports/pl3_asc.txt";
        String pl5File = args.length > 1 ? args[1] : "reports/pl5_asc.txt";
        String outFile = args.length > 2 ? args[2] : "reports/pl5_slice_500.txt";
        Loaded pl3 = load3(pl3File);
        Map<String, int[]> pl5 = load5(pl5File);
        int n = pl3.digits.length;
        int start = n - EVAL;
        if (start < 80) {
            throw new IllegalStateException("排列三历史不足 " + n);
        }
        int[] prev = null;
        int[] direct = new int[3];
        int[] group = new int[3];
        int scored = 0;
        int frontSame = 0;
        int missing = 0;
        StringBuilder lines = new StringBuilder();
        long t0 = System.currentTimeMillis();
        for (int t = start - 1; t < n; t++) {
            int[] bets = Flow1000Ranker.sanma(Arrays.copyOf(pl3.digits, t), true);
            if (prev != null) {
                int[] five = pl5.get(pl3.issues.get(t));
                if (five == null) {
                    missing++;
                } else {
                    boolean[] set = new boolean[1000];
                    boolean[] grouped = new boolean[1000];
                    putAll(set, grouped, prev);
                    putAll(set, grouped, bets);
                    int pl3Draw = code(pl3.digits[t]);
                    int[] draws = {
                            code(five, 0),
                            code(five, 1),
                            code(five, 2)
                    };
                    if (draws[0] == pl3Draw) {
                        frontSame++;
                    }
                    scored++;
                    StringBuilder mark = new StringBuilder();
                    for (int s = 0; s < 3; s++) {
                        boolean zx = set[draws[s]];
                        boolean zu = !zx && grouped[canon(draws[s])];
                        if (zx) {
                            direct[s]++;
                        } else if (zu) {
                            group[s]++;
                        }
                        mark.append(' ').append(SLICE[s]).append('=')
                                .append(String.format(Locale.ROOT, "%03d", draws[s]))
                                .append(zx ? "直" : zu ? "组" : "未");
                    }
                    lines.append(pl3.issues.get(t))
                            .append(" 排三=").append(String.format(Locale.ROOT, "%03d", pl3Draw))
                            .append(mark)
                            .append('\n');
                }
            }
            prev = bets;
            int done = t - (start - 1);
            if (done % 25 == 0 || t == n - 1) {
                System.out.println("排列五切片 进度 " + done + "/" + (EVAL + 1)
                        + " 已评" + scored
                        + " 前三直" + direct[0] + "组" + group[0]
                        + " 中三直" + direct[1] + "组" + group[1]
                        + " 后三直" + direct[2] + "组" + group[2]
                        + " 耗时" + (System.currentTimeMillis() - t0) + "ms");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("排列五 近").append(scored).append("期\n");
        sb.append("号码：排列三当期50注 + 上一期50注，相同号码只留一次，不补其他顺序。\n");
        sb.append("组选不含直选。前三/中三/后三用同一套号码分别对照。\n");
        sb.append("排列三开奖与排列五前三相同=").append(frontSame).append('/').append(scored).append('\n');
        if (missing > 0) {
            sb.append("排列五缺期=").append(missing).append('\n');
        }
        for (int s = 0; s < 3; s++) {
            sb.append(String.format(Locale.ROOT, "%s 直选=%d/%d (%.2f%%) 组选=%d/%d (%.2f%%)%n",
                    SLICE[s],
                    direct[s], scored, pct(direct[s], scored),
                    group[s], scored, pct(group[s], scored)));
        }
        sb.append("最近期=").append(pl3.issues.get(n - 1))
                .append(" 耗时").append(System.currentTimeMillis() - t0).append("ms\n\n");
        sb.append(lines);
        Path out = Path.of(outFile);
        Files.createDirectories(out.getParent() == null ? Path.of(".") : out.getParent());
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        System.out.println(sb.substring(0, Math.min(sb.length(), 700)));
    }

    private static double pct(int hit, int total) {
        return total == 0 ? 0 : 100.0 * hit / total;
    }

    private static int putAll(boolean[] set, boolean[] group, int[] bets) {
        if (bets == null) {
            return 0;
        }
        int added = 0;
        for (int id : bets) {
            if (id < 0 || id > 999 || set[id]) {
                continue;
            }
            set[id] = true;
            group[canon(id)] = true;
            added++;
        }
        return added;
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

    private static int code(int[] d) {
        return d[0] * 100 + d[1] * 10 + d[2];
    }

    private static int code(int[] five, int offset) {
        return five[offset] * 100 + five[offset + 1] * 10 + five[offset + 2];
    }

    private static Loaded load3(String file) throws Exception {
        List<String> issues = new ArrayList<>();
        List<int[]> rows = new ArrayList<>();
        for (String raw : Files.readString(Path.of(file)).split("\\R")) {
            String[] tokens = tokensOf(raw);
            if (tokens == null || tokens.length < 5) {
                continue;
            }
            issues.add(tokens[0]);
            rows.add(new int[]{digit(tokens[2]), digit(tokens[3]), digit(tokens[4])});
        }
        Loaded loaded = new Loaded();
        loaded.issues = issues;
        loaded.digits = rows.toArray(new int[0][]);
        return loaded;
    }

    private static Map<String, int[]> load5(String file) throws Exception {
        Map<String, int[]> map = new HashMap<>();
        for (String raw : Files.readString(Path.of(file)).split("\\R")) {
            String[] tokens = tokensOf(raw);
            if (tokens == null || tokens.length < 7) {
                continue;
            }
            map.put(tokens[0], new int[]{
                    digit(tokens[2]), digit(tokens[3]), digit(tokens[4]), digit(tokens[5]), digit(tokens[6])
            });
        }
        return map;
    }

    private static String[] tokensOf(String raw) {
        String line = raw.trim();
        if (line.isEmpty() || line.contains("期号")) {
            return null;
        }
        String[] tokens = line.split("[\\s,\\t]+");
        if (tokens.length == 0 || !tokens[0].matches("\\d{5,8}")) {
            return null;
        }
        return tokens;
    }

    private static int digit(String token) {
        if (token.length() != 1 || token.charAt(0) < '0' || token.charAt(0) > '9') {
            throw new IllegalArgumentException("号码不是一位数字: " + token);
        }
        return token.charAt(0) - '0';
    }

    private static final class Loaded {
        List<String> issues;
        int[][] digits;
    }
}
