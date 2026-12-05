package com.zfl.caipiao.utils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 近 500 期：本期 50 注并上上一期 50 注，每注补全不同顺序后再去重，只统计直选。
 */
public final class PermExpandBacktest {

    private static final int EVAL = 500;

    private PermExpandBacktest() {
    }

    public static void main(String[] args) throws Exception {
        String file = args[0];
        boolean pl3 = "pl3".equals(args[1]);
        String outFile = args[2];
        String name = pl3 ? "排列三" : "福彩3D";
        Loaded data = load(file);
        int n = data.digits.length;
        int start = n - EVAL;
        if (start < 80) {
            throw new IllegalStateException(name + " 历史不足 " + n);
        }
        boolean plain = args.length > 3 && "plain".equals(args[3]);
        int[] prev = null;
        int hits = 0;
        int groupHits = 0;
        int rawHits = 0;
        long sumBets = 0;
        int maxBets = -1;
        List<String> maxIssues = new ArrayList<>();
        StringBuilder lines = new StringBuilder();
        long t0 = System.currentTimeMillis();
        for (int t = start - 1; t < n; t++) {
            int[][] prefix = Arrays.copyOf(data.digits, t);
            int[] bets = Flow1000Ranker.sanma(prefix, pl3);
            if (prev != null) {
                int draw = code(data.digits[t]);
                int count;
                boolean direct;
                boolean grouped = false;
                if (plain) {
                    boolean[] set = new boolean[1000];
                    boolean[] group = new boolean[1000];
                    count = putAll(set, group, prev);
                    count += putAll(set, group, bets);
                    direct = set[draw];
                    grouped = !direct && group[canon(draw)];
                } else {
                    boolean[] set = new boolean[1000];
                    count = expand(set, prev);
                    count += expand(set, bets);
                    direct = set[draw];
                }
                if (direct) {
                    hits++;
                }
                if (grouped) {
                    groupHits++;
                }
                if (contains(bets, draw)) {
                    rawHits++;
                }
                sumBets += count;
                if (count > maxBets) {
                    maxBets = count;
                    maxIssues.clear();
                    maxIssues.add(data.issues.get(t) + "=" + String.format(Locale.ROOT, "%03d", draw) + " " + count + "注");
                } else if (count == maxBets) {
                    maxIssues.add(data.issues.get(t) + "=" + String.format(Locale.ROOT, "%03d", draw) + " " + count + "注");
                }
                lines.append(data.issues.get(t))
                        .append(' ').append(String.format(Locale.ROOT, "%03d", draw))
                        .append(" 注数=").append(count)
                        .append(direct ? " 直中" : grouped ? " 组中" : " 未中")
                        .append('\n');
            }
            prev = bets;
            int done = t - (start - 1);
            if (done % 25 == 0 || t == n - 1) {
                System.out.println(name + " 进度 " + done + "/" + (EVAL + 1)
                        + " 已评" + Math.max(0, done - 1)
                        + " 直中" + hits + " 组中" + groupHits
                        + " 耗时" + (System.currentTimeMillis() - t0) + "ms");
            }
        }
        int scored = EVAL;
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(" 近").append(scored).append("期\n");
        if (plain) {
            sb.append("方法：每期现行50注 + 上一期50注，不补其他顺序。相同号码只留一次。组选不含直选。\n");
            sb.append(String.format(Locale.ROOT, "直选=%d/%d (%.2f%%)%n", hits, scored, 100.0 * hits / scored));
            sb.append(String.format(Locale.ROOT, "组选=%d/%d (%.2f%%) 不含直选%n",
                    groupHits, scored, 100.0 * groupHits / scored));
            sb.append(String.format(Locale.ROOT, "去重后平均注数=%.1f 最多=%d注%n",
                    sumBets / (double) scored, maxBets));
        } else {
            sb.append("方法：每期现行50注 + 上一期50注，逐注补全全部不同顺序后去重。只计直选，组选不另计。\n");
            sb.append(String.format(Locale.ROOT, "直选=%d/%d (%.2f%%)%n", hits, scored, 100.0 * hits / scored));
            sb.append(String.format(Locale.ROOT, "平均注数=%.1f%n", sumBets / (double) scored));
            sb.append("注数最多=").append(maxBets).append("注");
            sb.append(" 共").append(maxIssues.size()).append("期");
            for (String s : maxIssues) {
                sb.append(" | ").append(s);
            }
            sb.append('\n');
        }
        sb.append(String.format(Locale.ROOT, "对照：当期50注本身直选=%d/%d (%.2f%%)%n",
                rawHits, scored, 100.0 * rawHits / scored));
        sb.append("最近期=").append(data.issues.get(n - 1))
                .append(" 开奖=").append(String.format(Locale.ROOT, "%03d", code(data.digits[n - 1])))
                .append(" 耗时").append(System.currentTimeMillis() - t0).append("ms\n\n");
        sb.append(lines);
        Path out = Path.of(outFile);
        Files.createDirectories(out.getParent());
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        System.out.println(sb.substring(0, Math.min(sb.length(), 600)));
    }

    /** 只放入原号。返回新增加的注数，同时记下组选形态。 */
    private static int putAll(boolean[] set, boolean[] group, int[] bets) {
        int added = 0;
        if (bets == null) {
            return 0;
        }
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

    private static int expand(boolean[] set, int[] bets) {
        int added = 0;
        if (bets == null) {
            return 0;
        }
        for (int id : bets) {
            if (id < 0 || id > 999) {
                continue;
            }
            int a = id / 100;
            int b = (id / 10) % 10;
            int c = id % 10;
            added += put(set, a * 100 + b * 10 + c);
            added += put(set, a * 100 + c * 10 + b);
            added += put(set, b * 100 + a * 10 + c);
            added += put(set, b * 100 + c * 10 + a);
            added += put(set, c * 100 + a * 10 + b);
            added += put(set, c * 100 + b * 10 + a);
        }
        return added;
    }

    private static int put(boolean[] set, int id) {
        if (set[id]) {
            return 0;
        }
        set[id] = true;
        return 1;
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

    private static int code(int[] d) {
        return d[0] * 100 + d[1] * 10 + d[2];
    }

    private static Loaded load(String file) throws Exception {
        List<String> issues = new ArrayList<>();
        List<int[]> rows = new ArrayList<>();
        for (String raw : Files.readString(Path.of(file)).split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.contains("期号")) {
                continue;
            }
            String[] tokens = line.split("[\\s,\\t]+");
            int issueAt = -1;
            for (int i = 0; i < tokens.length; i++) {
                if (tokens[i].matches("\\d{5,8}")) {
                    issueAt = i;
                    break;
                }
            }
            if (issueAt < 0 || issueAt + 4 >= tokens.length) {
                continue;
            }
            String d1 = tokens[issueAt + 2];
            String d2 = tokens[issueAt + 3];
            String d3 = tokens[issueAt + 4];
            if (d1.length() != 1 || d2.length() != 1 || d3.length() != 1) {
                continue;
            }
            issues.add(tokens[issueAt]);
            rows.add(new int[]{d1.charAt(0) - '0', d2.charAt(0) - '0', d3.charAt(0) - '0'});
        }
        Loaded loaded = new Loaded();
        loaded.issues = issues;
        loaded.digits = rows.toArray(new int[0][]);
        return loaded;
    }

    private static final class Loaded {
        List<String> issues;
        int[][] digits;
    }
}
