package com.zfl.caipiao.utils;

import com.alibaba.excel.EasyExcel;
import com.zfl.caipiao.export.CompareVO;
import com.zfl.caipiao.export.Hm;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * 3D / 排列三 1000 注直选排序。
 * <p>
 * 乐彩网、500 彩票网、购彩大神共用的定位框架：同位冷热、遗漏回补、邻期转移、
 * 重号、邻号（不绕 0/9）、跨位重号。每位先按近窗命中选出冷热窗口，再对 000–999
 * 打分。三码和大趋势都先留下 15 注，再补 5 注，一共 20 注。
 * 和旧 15 注比命中时直选优先：直选更多就整段换成新规则，直选相同再比组选。
 * 每期按离上一期最近的号码截取，避免 10 期窗口里 20 注基本不变。3D 和排列三各自现算。
 */
public final class Flow1000Ranker {

    public enum Strategy {
        HOT12, HOT30, HOT60, ADAPT3, ADAPT7, OMIT, COLD, TRANS, HABIT, BLEND, BLEND7, REVERT, MIX
    }

    public enum SanmaPick {
        T10, BOX4, BOX5, HAM, B30, META, COLD10
    }

    /**
     * 近 200 期、1680 期本地开奖上锁定。两位数字分布和汉明距离都贴着均匀理论，
     * 追热、转移、邻号把三码直选压在 1% 附近，不能当主模型。
     * <p>
     * 福彩3D：七码用遗漏回补，近 200 期全中 44%（均匀基线 34%）；胆码用自适应热号；
     * 大底取回补排序前 500，约 53%。三码取 1000 注里整注遗漏最长的 10 个（约 1.5%，10 注基线 1%）。
     * 排列三：七码和胆码用爆冷，七码约 42%、胆码约 71%（基线 66%），大底约 53%。
     * 三码在爆冷 1000 注排序上取近 40 期命中最密的 30 名爆流段，再撒 10 注（约 2%）。
     * 双胆把定位分最高的 6 个数字配成 3 组：3D 用重号邻号，排列三用近 60 期热号。
     */
    static Strategy sdStrategy = Strategy.OMIT;
    static SanmaPick sdPick = SanmaPick.COLD10;
    static boolean sdBurstPool = false;
    static Strategy plStrategy = Strategy.COLD;
    static SanmaPick plPick = SanmaPick.B30;
    static boolean plBurstPool = false;

    /** 旧平移扫描还在用。线上三码不再读这些窗口，只按最近 20 期现算。 */
    private static String sdCoverNote = "";
    private static String plCoverNote = "";
    private static volatile TrendCache sdTrendCache;
    private static volatile TrendCache plTrendCache;
    private static final Object SD_TREND_LOCK = new Object();
    private static final Object PL_TREND_LOCK = new Object();
    private static volatile ShortPick sdShort;
    private static volatile ShortPick plShort;
    private static final Object SD_SHORT_LOCK = new Object();
    private static final Object PL_SHORT_LOCK = new Object();
    /** 同一次短周期选规则里，同一套规则、同一个出票点只算一次。 */
    private static final ThreadLocal<Map<String, int[][]>> SHORT_TICKETS = new ThreadLocal<>();

    /** 三码平移窗口。衰减小于 1 时，窗口里越近的期越决定百十个差。 */
    static int sdWindow = 16;
    static int plWindow = 13;
    static double sdDecay = 1.0;
    static double plDecay = 0.60;
    static boolean sdRecentTie = false;
    static boolean plRecentTie = true;

    private static final SanmaPick[] META_ORDER = {
            SanmaPick.BOX5, SanmaPick.BOX4, SanmaPick.T10, SanmaPick.HAM, SanmaPick.B30
    };

    private Flow1000Ranker() {
    }

    public static int[][] matrix(List<String> codes) {
        int n = codes == null ? 0 : codes.size();
        int[][] m = new int[n][3];
        for (int i = 0; i < n; i++) {
            String s = codes.get(i);
            if (s == null) {
                continue;
            }
            s = s.trim();
            if (s.length() < 3) {
                s = ("000" + s).substring(s.length());
            }
            if (s.length() > 3) {
                s = s.substring(s.length() - 3);
            }
            for (int p = 0; p < 3; p++) {
                char ch = s.charAt(p);
                m[i][p] = ch >= '0' && ch <= '9' ? ch - '0' : 0;
            }
        }
        return m;
    }

    public static String describe(boolean pl3) {
        String note = pl3 ? plCoverNote : sdCoverNote;
        String game = pl3 ? "排列三" : "福彩3D";
        if (note == null || note.isEmpty()) {
        return game + ":三码" + NEW_OUT + "注按近" + SHORT_LOOK + "期直选、组选现选";
    }
    return game + ":三码" + NEW_OUT + "注 " + note;
    }

    public static String csv(int[] ids) {
        if (ids == null || ids.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.ROOT, "%03d", ids[i]));
        }
        return sb.toString();
    }

    /**
     * 五注。福彩3D取重邻孤评分最高的 5 注，排列三取位差评分最高的 5 注。
     * 再按近 15 期原号与开奖的同向差距平移；未中比例达到八成时只看近 5 期。
     */
    public static int[] fiveBets(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 2) {
            return new int[0];
        }
        int end = digits.length;
        return shiftFiveKeep(rawFive(digits, end, pl3), fiveBias(digits, end, pl3));
    }

    /** 本期偏差。页面用来标出下一期平移了多少。 */
    public static int[] fiveBiasNow(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 2) {
            return new int[]{0, 0, 0};
        }
        return fiveBias(digits, digits.length, pl3);
    }

    private static int[] rawFive(int[][] digits, int end, boolean pl3) {
        int[] full = pl3 ? posDiffAlgo(digits, end) : repeatGapAlgo(digits, end);
        int[] out = new int[5];
        boolean[] used = new boolean[1000];
        int f = 0;
        if (full != null) {
            for (int id : full) {
                if (f >= 5 || id < 0 || id > 999 || used[id]) {
                    continue;
                }
                used[id] = true;
                out[f++] = id;
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] fiveBias(int[][] digits, int end, boolean pl3) {
        int from15 = Math.max(2, end - 15);
        int n15 = end - from15;
        if (n15 < 4) {
            return new int[]{0, 0, 0};
        }
        int[][] err = new int[n15][3];
        int miss15 = 0;
        int miss5 = 0;
        int from5 = Math.max(from15, end - 5);
        for (int i = from15; i < end; i++) {
            int[] bets = rawFive(digits, i, pl3);
            int draw = digits[i][0] * 100 + digits[i][1] * 10 + digits[i][2];
            int[] one = closestError(bets, bets.length, draw);
            int at = i - from15;
            err[at][0] = one[0];
            err[at][1] = one[1];
            err[at][2] = one[2];
            if (one[0] != 0 || one[1] != 0 || one[2] != 0) {
                miss15++;
                if (i >= from5) {
                    miss5++;
                }
            }
        }
        int n5 = end - from5;
        double missRate = Math.max(n5 == 0 ? 0 : miss5 / (double) n5, miss15 / (double) n15);
        if (missRate <= 0) {
            return new int[]{0, 0, 0};
        }
        int recent5At = from5 - from15;
        int[] bias = new int[3];
        int useFrom = missRate >= 0.8 && recent5At > 0 ? recent5At : 0;
        for (int p = 0; p < 3; p++) {
            bias[p] = agreedBias(err, useFrom, p, missRate);
        }
        return bias;
    }

    private static int[] shiftFiveKeep(int[] bets, int[] shift) {
        if (bets == null) {
            return new int[0];
        }
        if (shift == null || (shift[0] == 0 && shift[1] == 0 && shift[2] == 0)) {
            return bets;
        }
        int[] out = new int[bets.length];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int id : bets) {
            if (f >= out.length) {
                break;
            }
            f = putMix(out, used, f, shiftId(id, shift));
        }
        for (int id : bets) {
            if (f >= out.length) {
                break;
            }
            f = putMix(out, used, f, id);
        }
        return Arrays.copyOf(out, f);
    }

    /** 本期 50 注。页面三码列用这个。 */
    public static int[] sanma(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 40) {
            return new int[0];
        }
        return shiftSanma(digits, digits.length, pl3);
    }

    public static int algoCount() {
        return ALGO_NAMES.length;
    }

    public static String algoName(int id) {
        return ALGO_NAMES[id];
    }

    public static int[] algoAt(int id, int[][] digits, int end) {
        return makeAlgo(id, digits, end);
    }

    /** 只用前 end 期选本期 50 注。 */
    public static int[] sanmaAt(int[][] digits, int end, boolean pl3) {
        if (digits == null || end < 40) {
            return new int[0];
        }
        return shiftSanma(digits, Math.min(end, digits.length), pl3);
    }

    /**
     * 本期 50 注排在前面，再拼上一期那 50 注里还没出现的号。
     * 上一期只用再往前一期的开奖，不把刚开出的号码算进去。
     */
    public static int[] sanmaPlusPrev(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 40) {
            return new int[0];
        }
        int end = digits.length;
        int[] prev = new int[0];
        if (end > 40) {
            prev = shiftSanma(Arrays.copyOf(digits, end - 1), end - 1, pl3);
        }
        int[] now = shiftSanma(digits, end, pl3);
        return unionTickets(now, prev);
    }

    /** 先留本期，再补上一期里没有的号。 */
    private static int[] unionTickets(int[] now, int[] prev) {
        boolean[] used = new boolean[1000];
        int nNow = now == null ? 0 : now.length;
        int nPrev = prev == null ? 0 : prev.length;
        int[] out = new int[nNow + nPrev];
        int f = 0;
        f = appendTickets(out, used, f, now);
        f = appendTickets(out, used, f, prev);
        return Arrays.copyOf(out, f);
    }

    private static int appendTickets(int[] out, boolean[] used, int f, int[] src) {
        if (src == null) {
            return f;
        }
        for (int id : src) {
            if (id < 0 || id > 999 || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
        }
        return f;
    }

    /**
     * 用 train 上选出的近 30 期规则，回放到 prefix 这一期。
     * 用来把「留下」的那条规则写回最近几期，而不是每一期再另选一条。
     */
    public static int[] sanmaLocked(int[][] train, int[][] prefix, boolean pl3) {
        if (prefix == null || prefix.length < 40) {
            return new int[0];
        }
        if (train == null || train.length < 40) {
            return sanma(prefix, pl3);
        }
        FiftyRule rule = pickFifty(train, train.length, pl3, false);
        return fiftyTickets(prefix, prefix.length, rule);
    }

    /** 在全部已开奖上留下短周期规则，同一条规则回放各期。 */
    private static TenRule ensureShortRule(int[][] digits, boolean pl3) {
        int end = digits.length;
        int mark = shortMark(digits, end);
        ShortPick cache = pl3 ? plShort : sdShort;
        if (cache != null && cache.n == end && cache.mark == mark && cache.rule != null) {
            return cache.rule;
        }
        sanma(digits, pl3);
        cache = pl3 ? plShort : sdShort;
        if (cache != null && cache.rule != null) {
            return cache.rule;
        }
        return highRule(pl3);
    }

    /** 按最新大趋势规则重写两边最近 500 期。 */
    public static void rewriteLatestTrend() {
        writeTrendHistory("福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
        writeTrendHistory("排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
    }

    /** 大趋势三码：规则仍按 15 注在最近 200 期上留下，发出去时再动态补到 20 注。 */
    public static final int TREND_LOOK = 200;
    /** 大趋势和短周期三码在页面和文件里保留的期数。选规则仍用上面的 200 期。 */
    public static final int HISTORY_KEEP = 500;
    /** 选规则、快扫、重合都按这 15 注，避免补票把已经中过的直选换掉。 */
    public static final int TREND_OUT = 15;
    /** 大趋势发出的注数。前 15 注是原规则，后 5 注是动态补票。 */
    public static final int ISSUED_OUT = 20;
    /** 旧 30 注扩票，只留给对照。现行短周期和大趋势都按 NEW_OUT 出 50 注。 */
    public static final int SHORT_OUT = 30;
    /** 重新制定的出票注数。短周期和大趋势都用这个数。 */
    public static final int NEW_OUT = 50;
    /** 选规则时，最近 15 期的直选排在所有指标前面。 */
    private static final int NEW_RECENT = 15;
    /** 合并后的三码回测期数。近 15 期直选优先，再比这 500 期的直选和直选+组选。 */
    private static final int NEW_BACK = 500;
    /** 大趋势快扫的期数。先在最近这些期里留前 48 套，再回放整个窗口。 */
    private static final int NEW_TREND_FAST = 60;
    /** 大趋势快扫后留下的套数。 */
    private static final int NEW_TREND_KEEP = 48;

    public static int[][] digitsOf(List<Hm> list) {
        int n = list == null ? 0 : list.size();
        int[][] m = new int[n][3];
        for (int i = 0; i < n; i++) {
            Hm hm = list.get(i);
            if (hm == null) {
                continue;
            }
            m[i][0] = oneDigit(hm.getQ1());
            m[i][1] = oneDigit(hm.getQ2());
            m[i][2] = oneDigit(hm.getQ3());
        }
        return m;
    }

    public static boolean trendReady(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 40) {
            return true;
        }
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        return cache != null && cache.rule != null;
    }

    public static String trendNote(boolean pl3) {
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        return cache == null || cache.note == null ? "" : cache.note;
    }

    /** 定时任务和三码一起调用。页面请求不会走到这里。 */
    public static void computeTrend(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 40) {
            return;
        }
        Object lock = pl3 ? PL_TREND_LOCK : SD_TREND_LOCK;
        synchronized (lock) {
            TenRule rule;
            String note;
            try {
                TrendCache picked = pickTrend(digits, pl3);
                rule = picked.rule;
                note = picked.note;
            } catch (RuntimeException ex) {
                ex.printStackTrace();
                rule = retarget(highRule(pl3), TREND_LOOK);
                note = "近" + TREND_LOOK + " 回退现行规则";
            }
            TrendCache prev = pl3 ? plTrendCache : sdTrendCache;
            TrendCache next = new TrendCache();
            next.n = digits.length;
            next.tail = code(digits[digits.length - 1]);
            next.rule = rule;
            next.note = prev != null && prev.note != null
                    && (prev.note.contains("原15注") || prev.note.contains("动态调整")) ? prev.note : note;
            if (prev != null && prev.draws != null) {
                next.draws = prev.draws;
            }
            if (pl3) {
                plTrendCache = next;
            } else {
                sdTrendCache = next;
            }
            String nextBets = csv(publishTickets(digits, digits.length, pl3, rule));
            System.out.println((pl3 ? "排列三" : "福彩3D") + " 大趋势三码 " + note + " 下期 " + nextBets);
        }
    }

    public static void saveTrend(String path, boolean pl3) {
        if (path == null || path.isBlank()) {
            return;
        }
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (cache == null) {
            return;
        }
        StringBuilder text = new StringBuilder();
        if (cache.rule != null) {
            TenRule rule = cache.rule;
            text.append(rule.kind).append(' ').append(rule.window).append(' ')
                    .append(rule.a).append(' ').append(rule.b).append(' ').append(rule.c).append(' ')
                    .append(rule.pos).append(' ').append(rule.delta).append(' ')
                    .append(String.format(Locale.ROOT, "%.4f", rule.decay)).append(' ')
                    .append(rule.fresh).append(' ').append(rule.cut).append(' ').append(rule.keep).append('\n');
            text.append(cache.note == null ? "" : cache.note).append('\n');
        }
        text.append("#issues\n");
        if (cache.draws != null) {
            for (TrendDraw draw : cache.draws) {
                text.append(draw.qh == null ? "" : draw.qh).append('\t')
                        .append(draw.bets == null ? "" : draw.bets).append('\t')
                        .append(draw.realHm == null ? "" : draw.realHm).append('\n');
            }
        }
        try {
            Path file = Path.of(path);
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    /** 15 点任务留下的下一期 15 注。已有未开奖记录则覆盖，不另起一行。 */
    public static void saveTrendIssue(String path, boolean pl3, String qh, String bets) {
        if (path == null || path.isBlank() || bets == null || bets.isBlank()) {
            return;
        }
        Object lock = pl3 ? PL_TREND_LOCK : SD_TREND_LOCK;
        synchronized (lock) {
            TrendCache cache = ensureTrendCache(pl3);
            String issue = qh == null ? "" : qh.trim();
            TrendDraw hit = null;
            for (int i = cache.draws.size() - 1; i >= 0; i--) {
                TrendDraw draw = cache.draws.get(i);
                if (!issue.isEmpty() && issue.equals(trimToEmpty(draw.qh))) {
                    hit = draw;
                    break;
                }
                if (trimToEmpty(draw.realHm).isEmpty()
                        && (trimToEmpty(draw.qh).isEmpty() || issue.isEmpty() || issue.equals(trimToEmpty(draw.qh)))) {
                    hit = draw;
                    break;
                }
            }
            if (hit == null) {
                hit = new TrendDraw();
                cache.draws.add(hit);
            }
            if (!issue.isEmpty()) {
                hit.qh = issue;
            }
            hit.bets = bets;
            trimTrendDraws(cache);
            saveTrend(path, pl3);
            System.out.println((pl3 ? "排列三" : "福彩3D") + " 大趋势三码 待开奖 " + trimToEmpty(hit.qh) + " " + bets);
        }
    }

    /** 当期没有开奖号时，去掉还没写入开奖号的大趋势三码。已开奖的行保留。 */
    public static void dropTrendIssue(String path, boolean pl3, String qh) {
        if (path == null || path.isBlank()) {
            return;
        }
        Object lock = pl3 ? PL_TREND_LOCK : SD_TREND_LOCK;
        synchronized (lock) {
            TrendCache cache = ensureTrendCache(pl3);
            String issue = qh == null ? "" : qh.trim();
            boolean removed = cache.draws.removeIf(draw -> trimToEmpty(draw.realHm).isEmpty()
                    && (issue.isEmpty()
                    || issue.equals(trimToEmpty(draw.qh))
                    || trimToEmpty(draw.qh).isEmpty()));
            if (removed) {
                saveTrend(path, pl3);
                System.out.println((pl3 ? "排列三" : "福彩3D") + " 大趋势三码 无开奖已删除 期号=" + issue);
            }
        }
    }

    /** 22 点任务把当期开奖号写到已保存的趋势三码上。 */
    public static void writeTrendDraw(String path, boolean pl3, String qh, String realHm, String betsIfMissing) {
        if (path == null || path.isBlank() || realHm == null || realHm.isBlank()) {
            return;
        }
        Object lock = pl3 ? PL_TREND_LOCK : SD_TREND_LOCK;
        synchronized (lock) {
            TrendCache cache = ensureTrendCache(pl3);
            String issue = qh == null ? "" : qh.trim();
            String drawn = realHm.trim();
            TrendDraw exact = null;
            TrendDraw pending = null;
            for (TrendDraw draw : cache.draws) {
                if (!issue.isEmpty() && issue.equals(trimToEmpty(draw.qh))) {
                    exact = draw;
                }
                if (trimToEmpty(draw.realHm).isEmpty()) {
                    pending = draw;
                }
            }
            TrendDraw hit = exact;
            if (hit == null && pending != null
                    && (trimToEmpty(pending.qh).isEmpty() || issue.equals(trimToEmpty(pending.qh)))) {
                hit = pending;
            }
            if (hit == null) {
                hit = new TrendDraw();
                cache.draws.add(hit);
            }
            if (!issue.isEmpty()) {
                hit.qh = issue;
            }
            if (trimToEmpty(hit.bets).isEmpty() && betsIfMissing != null && !betsIfMissing.isBlank()) {
                hit.bets = betsIfMissing;
            }
            hit.realHm = drawn;
            trimTrendDraws(cache);
            saveTrend(path, pl3);
            System.out.println((pl3 ? "排列三" : "福彩3D") + " 大趋势三码 开奖号 " + trimToEmpty(hit.qh) + " " + drawn);
        }
    }

    public static String trendIssuedBets(boolean pl3, String qh) {
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (cache == null || cache.draws == null || qh == null || qh.isBlank()) {
            return null;
        }
        String issue = qh.trim();
        for (int i = cache.draws.size() - 1; i >= 0; i--) {
            TrendDraw draw = cache.draws.get(i);
            if (issue.equals(trimToEmpty(draw.qh)) && !trimToEmpty(draw.bets).isEmpty()) {
                return draw.bets;
            }
        }
        return null;
    }

    /** 尚未写入开奖号的一期。返回 [期号, 15注]，没有则 null。 */
    public static String[] trendOpenIssue(boolean pl3) {
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (cache == null || cache.draws == null) {
            return null;
        }
        for (int i = cache.draws.size() - 1; i >= 0; i--) {
            TrendDraw draw = cache.draws.get(i);
            if (trimToEmpty(draw.realHm).isEmpty() && !trimToEmpty(draw.bets).isEmpty()) {
                return new String[]{trimToEmpty(draw.qh), draw.bets};
            }
        }
        return null;
    }

    private static TrendCache ensureTrendCache(boolean pl3) {
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (cache == null) {
            cache = new TrendCache();
            if (pl3) {
                plTrendCache = cache;
            } else {
                sdTrendCache = cache;
            }
        }
        if (cache.draws == null) {
            cache.draws = new ArrayList<>();
        }
        return cache;
    }

    private static void trimTrendDraws(TrendCache cache) {
        int pending = 0;
        for (TrendDraw draw : cache.draws) {
            if (trimToEmpty(draw.realHm).isEmpty()) {
                pending++;
            }
        }
        int cap = HISTORY_KEEP + pending;
        while (cache.draws.size() > cap) {
            cache.draws.remove(0);
        }
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    public static void loadTrend(String path, boolean pl3) {
        if (path == null || path.isBlank()) {
            return;
        }
        Path file = Path.of(path);
        if (!Files.exists(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return;
            }
            TrendCache cache = new TrendCache();
            int start = 0;
            String[] parts = lines.get(0).trim().split("\\s+");
            if (parts.length >= 11 && !"#issues".equals(lines.get(0).trim())) {
                TenRule rule = new TenRule(
                        Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                        Integer.parseInt(parts[2]), Integer.parseInt(parts[3]), Integer.parseInt(parts[4]),
                        Integer.parseInt(parts[5]), Integer.parseInt(parts[6]));
                rule.decay = Double.parseDouble(parts[7]);
                rule.fresh = Integer.parseInt(parts[8]);
                rule.cut = Integer.parseInt(parts[9]);
                rule.keep = Integer.parseInt(parts[10]);
                cache.rule = rule;
                if (lines.size() > 1 && !"#issues".equals(lines.get(1).trim())) {
                    cache.note = lines.get(1);
                }
                start = 1;
            }
            boolean issues = false;
            for (int i = start; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line == null || line.isBlank()) {
                    continue;
                }
                if ("#issues".equals(line.trim())) {
                    issues = true;
                    continue;
                }
                if (!issues) {
                    continue;
                }
                String[] cols = line.split("\t", -1);
                TrendDraw draw = new TrendDraw();
                draw.qh = cols.length > 0 ? cols[0].trim() : "";
                draw.bets = cols.length > 1 ? cols[1].trim() : "";
                draw.realHm = cols.length > 2 ? cols[2].trim() : "";
                cache.draws.add(draw);
            }
            if (cache.rule == null && cache.draws.isEmpty()) {
                return;
            }
            if (pl3) {
                plTrendCache = cache;
            } else {
                sdTrendCache = cache;
            }
            System.out.println((pl3 ? "排列三" : "福彩3D") + " 大趋势三码 已载入 "
                    + (cache.note == null ? "" : cache.note) + " 记录" + cache.draws.size());
        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    /** end 不含当期。end 等于开奖长度时，出的是下一期。用已保存的大趋势规则，不在页面请求里重选。 */
    public static String trendCsv(int[][] digits, int end, boolean pl3) {
        if (digits == null || end < 40) {
            return "";
        }
        TenRule rule = trendRule(pl3);
        if (rule == null) {
            return "";
        }
        int at = Math.min(end, digits.length);
        if (at < 40) {
            return "";
        }
        return csv(publishTickets(digits, at, pl3, rule));
    }

    /**
     * 福彩3D 三码和大趋势：动态调整没有减少直选，后 5 注按近 30 期直选切换。
     * 排列三三码 7 直降到 6 直、排列三大趋势 11 直降到 10 直，仍用固定补法。
     */
    private static int[] publishTickets(int[][] digits, int end, boolean pl3, TenRule rule) {
        if (!pl3) {
            return dynamicTickets(digits, end, pl3, rule);
        }
        return issuedTickets(digits, end, pl3, rule);
    }

    private static int[] shiftSanma(int[][] digits, int end, boolean pl3) {
        return nearSanma(digits, end, pl3);
    }

    /** 改法之前的整组平移，只留给近30期对照。 */
    private static int[] legacyShiftSanma(int[][] digits, boolean pl3) {
        int end = digits.length;
        int[] base = base20(digits, end, pl3);
        int window = pl3 ? plWindow : sdWindow;
        int[] off = fitShift(digits, end, pl3, window, 1, true);
        return applyShift(base, off[0], off[1], off[2], true, false);
    }

    /* ==================== 重新制定的 50 注选法，短周期和大趋势共用 ==================== */

    /** 一套 50 注规则：冷热、窗口、衰减、三位各取几、一位平移。 */
    private static final class FiftyRule {
        /** 2 热位，3 冷位，9 热冷各半。 */
        final int kind;
        final int window;
        final double decay;
        final int a;
        final int b;
        final int c;
        /** -1 不平移。0 百位，1 十位，2 个位。 */
        final int pos;
        final int delta;
        /** 最近 15 期的直选期数。 */
        int r15;
        /** 评估窗里直选期数。 */
        int zx;
        /** 评估窗里组选期数，含直选。 */
        int grp;

        FiftyRule(int kind, int window, double decay, int a, int b, int c, int pos, int delta) {
            this.kind = kind;
            this.window = window;
            this.decay = decay;
            this.a = a;
            this.b = b;
            this.c = c;
            this.pos = pos;
            this.delta = delta;
        }

        String body() {
            String s = switch (kind) {
                case 2 -> "热位" + window;
                case 3 -> "冷位" + window;
                default -> "热冷各半" + window;
            };
            s += " " + a + "x" + b + "x" + c;
            if (decay < 0.999) {
                s += String.format(Locale.ROOT, " 衰减%.2f", decay);
            }
            if (pos >= 0) {
                s += (pos == 0 ? " 百" : pos == 1 ? " 十" : " 个") + (delta > 0 ? "+1" : "-1");
            }
            return s;
        }
    }

    /** 选出的规则、说明和当期票。n 是数据长度，mark 是数据指纹。 */
    private static final class FiftyPick {
        int n;
        int mark;
        FiftyRule rule;
        String note;
        int[] bets;
    }

    private static FiftyPick sdFiftyShort, plFiftyShort, sdFiftyOlder, plFiftyOlder, sdFiftyTrend, plFiftyTrend;

    /** 一套窗口、衰减、冷热和平移在评估期内每期每位的数字排序和分。 */
    private static final class FiftyPack {
        int[][][] ord;
        double[][][] sc;
    }

    /** 50 注的格子：三位各取 3~8 个，组合数 50~200，保证能填满 50 注。 */
    private static List<int[]> fiftySizes() {
        List<int[]> out = new ArrayList<>();
        for (int a = 3; a <= 8; a++) {
            for (int b = 3; b <= 8; b++) {
                for (int c = 3; c <= 8; c++) {
                    int prod = a * b * c;
                    if (prod >= NEW_OUT && prod <= 200) {
                        out.add(new int[]{a, b, c});
                    }
                }
            }
        }
        return out;
    }

    /** 评估期内每期每位的衰减热频，归一到 0~1。 */
    private static double[][][] hotSpan(int[][] digits, int from, int end, int window, double decay) {
        int len = end - from;
        double[][][] hot = new double[len][3][10];
        for (int i = 0; i < len; i++) {
            double[][] pos = hotPos(digits, from + i, window, decay);
            for (int p = 0; p < 3; p++) {
                double max = 0;
                for (int d = 0; d < 10; d++) {
                    max = Math.max(max, pos[p][d]);
                }
                for (int d = 0; d < 10; d++) {
                    hot[i][p][d] = max > 0 ? pos[p][d] / max : 0;
                }
            }
        }
        return hot;
    }

    /** 评估期内每期每位的遗漏，归一到 0~1。 */
    private static double[][][] coldSpan(int[][] digits, int from, int end) {
        int len = end - from;
        double[][][] cold = new double[len][3][10];
        for (int i = 0; i < len; i++) {
            for (int p = 0; p < 3; p++) {
                int[] om = omission(digits, from + i, p);
                int max = 1;
                for (int d = 0; d < 10; d++) {
                    max = Math.max(max, om[d]);
                }
                for (int d = 0; d < 10; d++) {
                    cold[i][p][d] = om[d] / (double) max;
                }
            }
        }
        return cold;
    }

    /** 把热频和遗漏按冷热配比合成定位分，再按平移换位，最后排出每位 0~9 的顺序。 */
    private static FiftyPack buildFiftyPack(double[][][] hot, double[][][] cold, int kind, int pos, int delta) {
        FiftyPack pack = new FiftyPack();
        int len = hot.length;
        pack.ord = new int[len][3][10];
        pack.sc = new double[len][3][10];
        double wHot = kind == 2 ? 1.0 : kind == 3 ? 0.0 : 0.6;
        double wCold = 1.0 - wHot;
        for (int i = 0; i < len; i++) {
            for (int p = 0; p < 3; p++) {
                for (int d = 0; d < 10; d++) {
                    int src = pos == p ? (d - delta + 10) % 10 : d;
                    pack.sc[i][p][d] = wHot * hot[i][p][src] + wCold * cold[i][p][src];
                }
                orderDigits(pack.sc[i][p], pack.ord[i][p]);
            }
        }
        return pack;
    }

    /** 三位各取前几，按每位分数之和从高到低填满 out。三位列表必须已按分排好。 */
    private static void topBySum(int[] o0, double[] s0, int aN,
                                  int[] o1, double[] s1, int bN,
                                  int[] o2, double[] s2, int cN,
                                  int[] out) {
        if (aN <= 0 || bN <= 0 || cN <= 0) {
            return;
        }
        int limit = out.length;
        int cap = Math.min(aN * bN * cN, limit) * 3 + 4;
        int[] hi = new int[cap];
        int[] hj = new int[cap];
        int[] hk = new int[cap];
        double[] hv = new double[cap];
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        hi[0] = 0;
        hj[0] = 0;
        hk[0] = 0;
        hv[0] = s0[o0[0]] + s1[o1[0]] + s2[o2[0]];
        int hn = 1;
        seen.add(0L);
        int f = 0;
        while (hn > 0 && f < limit) {
            int i = hi[0];
            int j = hj[0];
            int k = hk[0];
            out[f++] = o0[i] * 100 + o1[j] * 10 + o2[k];
            hn--;
            if (hn > 0) {
                hi[0] = hi[hn];
                hj[0] = hj[hn];
                hk[0] = hk[hn];
                hv[0] = hv[hn];
                fiftySiftDown(hi, hj, hk, hv, hn);
            }
            if (i + 1 < aN && seen.add((i + 1) * 100L + j * 10L + k)) {
                fiftyPush(hi, hj, hk, hv, hn, i + 1, j, k, s0[o0[i + 1]] + s1[o1[j]] + s2[o2[k]]);
                hn++;
            }
            if (j + 1 < bN && seen.add(i * 100L + (j + 1) * 10L + k)) {
                fiftyPush(hi, hj, hk, hv, hn, i, j + 1, k, s0[o0[i]] + s1[o1[j + 1]] + s2[o2[k]]);
                hn++;
            }
            if (k + 1 < cN && seen.add(i * 100L + j * 10L + (k + 1))) {
                fiftyPush(hi, hj, hk, hv, hn, i, j, k + 1, s0[o0[i]] + s1[o1[j]] + s2[o2[k + 1]]);
                hn++;
            }
        }
    }

    private static void fiftyPush(int[] hi, int[] hj, int[] hk, double[] hv,
                                  int hn, int i, int j, int k, double v) {
        hi[hn] = i;
        hj[hn] = j;
        hk[hn] = k;
        hv[hn] = v;
        int c = hn;
        while (c > 0) {
            int p = (c - 1) / 2;
            if (hv[p] >= hv[c]) {
                break;
            }
            int ti = hi[p];
            hi[p] = hi[c];
            hi[c] = ti;
            int tj = hj[p];
            hj[p] = hj[c];
            hj[c] = tj;
            int tk = hk[p];
            hk[p] = hk[c];
            hk[c] = tk;
            double tv = hv[p];
            hv[p] = hv[c];
            hv[c] = tv;
            c = p;
        }
    }

    private static void fiftySiftDown(int[] hi, int[] hj, int[] hk, double[] hv, int hn) {
        int c = 0;
        while (true) {
            int l = c * 2 + 1;
            if (l >= hn) {
                break;
            }
            int r = l + 1;
            int m = (r < hn && hv[r] > hv[l]) ? r : l;
            if (hv[c] >= hv[m]) {
                break;
            }
            int ti = hi[m];
            hi[m] = hi[c];
            hi[c] = ti;
            int tj = hj[m];
            hj[m] = hj[c];
            hj[c] = tj;
            int tk = hk[m];
            hk[m] = hk[c];
            hk[c] = tk;
            double tv = hv[m];
            hv[m] = hv[c];
            hv[c] = tv;
            c = m;
        }
    }

    /** 负数表示 a 排前面。近15直选 → 全窗直选 → 全窗直选+组选，最后按说明拆平。 */
    private static int fiftyOrder(FiftyRule a, FiftyRule b) {
        if (a.r15 != b.r15) {
            return Integer.compare(b.r15, a.r15);
        }
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        if (a.zx + a.grp != b.zx + b.grp) {
            return Integer.compare(b.zx + b.grp, a.zx + a.grp);
        }
        return a.body().compareTo(b.body());
    }

    private static void keepFifty(List<FiftyRule> top, FiftyRule r, int keepN) {
        if (keepN <= 0) {
            return;
        }
        int at = 0;
        while (at < top.size() && fiftyOrder(r, top.get(at)) >= 0) {
            at++;
        }
        top.add(at, r);
        if (top.size() > keepN) {
            top.remove(top.size() - 1);
        }
    }

    /**
     * 重新制定的选规则。50 注全部由规则的定位分排出来。
     * 比较：近 15 期直选多的优先；打平比近 500 期直选；再打平比近 500 期直选+组选。
     * 短周期和大趋势已经合并，窗口同时包含 20、50、100、200 期。
     */
    private static FiftyRule pickFifty(int[][] digits, int end, boolean pl3, boolean trend) {
        long t0 = System.currentTimeMillis();
        String name = pl3 ? "排列三" : "福彩3D";
        int from = Math.max(40, end - NEW_BACK);
        int fastFrom = from;
        int fastLen = end - fastFrom;
        int recentFrom = end - Math.min(NEW_RECENT, fastLen);
        List<int[]> sizes = fiftySizes();
        double[][][] coldFast = coldSpan(digits, fastFrom, end);
        Map<String, double[][][]> hotFast = new HashMap<>();
        List<FiftyRule> top = new ArrayList<>();
        int keepN = 1;
        int[] out = new int[NEW_OUT];
        for (int window : new int[]{20, 50, 100, 200}) {
            for (double decay : new double[]{1.0, 0.92}) {
                String key = window + ":" + decay;
                double[][][] hot = hotFast.get(key);
                if (hot == null) {
                    hot = hotSpan(digits, fastFrom, end, window, decay);
                    hotFast.put(key, hot);
                }
                for (int kind : new int[]{2, 3, 9}) {
                    for (int pos = -1; pos <= 2; pos++) {
                        int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                        for (int delta : deltas) {
                            FiftyPack pack = buildFiftyPack(hot, coldFast, kind, pos, delta);
                            for (int[] sz : sizes) {
                                FiftyRule r = new FiftyRule(kind, window, decay, sz[0], sz[1], sz[2], pos, delta);
                                for (int i = 0; i < fastLen; i++) {
                                    topBySum(pack.ord[i][0], pack.sc[i][0], sz[0],
                                            pack.ord[i][1], pack.sc[i][1], sz[1],
                                            pack.ord[i][2], pack.sc[i][2], sz[2], out);
                                    int id = code(digits[fastFrom + i]);
                                    boolean direct = false;
                                    for (int x = 0; x < NEW_OUT; x++) {
                                        if (out[x] == id) {
                                            direct = true;
                                            break;
                                        }
                                    }
                                    if (direct) {
                                        r.zx++;
                                        r.grp++;
                                        if (fastFrom + i >= recentFrom) {
                                            r.r15++;
                                        }
                                    } else if (groupHit(out, id)) {
                                        r.grp++;
                                    }
                                }
                                keepFifty(top, r, keepN);
                            }
                        }
                    }
                }
            }
        }
        FiftyRule chosen = top.isEmpty()
                ? new FiftyRule(2, trend ? 100 : 20, 1.0, 5, 5, 4, -1, 0)
                : top.get(0);
        if (trend && top.size() > 1) {
            int fullLen = end - from;
            double[][][] coldFull = coldSpan(digits, from, end);
            Map<String, double[][][]> hotFull = new HashMap<>();
            int rFrom = end - Math.min(NEW_RECENT, fullLen);
            for (FiftyRule r : top) {
                String key = r.window + ":" + r.decay;
                double[][][] hot = hotFull.get(key);
                if (hot == null) {
                    hot = hotSpan(digits, from, end, r.window, r.decay);
                    hotFull.put(key, hot);
                }
                FiftyPack pack = buildFiftyPack(hot, coldFull, r.kind, r.pos, r.delta);
                r.zx = 0;
                r.grp = 0;
                r.r15 = 0;
                for (int i = 0; i < fullLen; i++) {
                    topBySum(pack.ord[i][0], pack.sc[i][0], r.a,
                            pack.ord[i][1], pack.sc[i][1], r.b,
                            pack.ord[i][2], pack.sc[i][2], r.c, out);
                    int id = code(digits[from + i]);
                    boolean direct = false;
                    for (int x = 0; x < NEW_OUT; x++) {
                        if (out[x] == id) {
                            direct = true;
                            break;
                        }
                    }
                    if (direct) {
                        r.zx++;
                        r.grp++;
                        if (from + i >= rFrom) {
                            r.r15++;
                        }
                    } else if (groupHit(out, id)) {
                        r.grp++;
                    }
                }
            }
            top.sort(Flow1000Ranker::fiftyOrder);
            chosen = top.get(0);
        }
        int evalLen = end - from;
        System.out.println(name + " 三码" + NEW_OUT + "注 近15 " + chosen.r15
                + "直 近" + evalLen + " " + chosen.zx + "直" + chosen.grp + "组 " + chosen.body()
                + " 耗时" + (System.currentTimeMillis() - t0) + "ms");
        return chosen;
    }

    /** 用这套规则在 end 期出 50 注。只用 end 以前的数据。 */
    private static int[] fiftyTickets(int[][] digits, int end, FiftyRule r) {
        double[][] hotRaw = hotPos(digits, end, r.window, r.decay);
        double[][] hot = new double[3][10];
        double[][] cold = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            double hm = 0;
            for (int d = 0; d < 10; d++) {
                hm = Math.max(hm, hotRaw[p][d]);
            }
            int omMax = 1;
            for (int d = 0; d < 10; d++) {
                omMax = Math.max(omMax, om[d]);
            }
            for (int d = 0; d < 10; d++) {
                hot[p][d] = hm > 0 ? hotRaw[p][d] / hm : 0;
                cold[p][d] = om[d] / (double) omMax;
            }
        }
        double wHot = r.kind == 2 ? 1.0 : r.kind == 3 ? 0.0 : 0.6;
        double wCold = 1.0 - wHot;
        int[][] ord = new int[3][10];
        double[][] sc = new double[3][10];
        for (int p = 0; p < 3; p++) {
            for (int d = 0; d < 10; d++) {
                int src = r.pos == p ? (d - r.delta + 10) % 10 : d;
                sc[p][d] = wHot * hot[p][src] + wCold * cold[p][src];
            }
            orderDigits(sc[p], ord[p]);
        }
        int[] out = new int[NEW_OUT];
        topBySum(ord[0], sc[0], Math.min(r.a, 10), ord[1], sc[1], Math.min(r.b, 10),
                ord[2], sc[2], Math.min(r.c, 10), out);
        return out;
    }

    /** 大趋势的规则缓存。数据变化才重选。 */
    private static FiftyPick ensureFiftyTrend(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 40) {
            return null;
        }
        int mark = trendMark(digits);
        FiftyPick cache = pl3 ? plFiftyTrend : sdFiftyTrend;
        if (cache != null && cache.n == digits.length && cache.mark == mark && cache.bets != null) {
            return cache;
        }
        Object lock = pl3 ? PL_TREND_LOCK : SD_TREND_LOCK;
        synchronized (lock) {
            cache = pl3 ? plFiftyTrend : sdFiftyTrend;
            if (cache != null && cache.n == digits.length && cache.mark == mark && cache.bets != null) {
                return cache;
            }
            FiftyRule rule = pickFifty(digits, digits.length, pl3, true);
            FiftyPick picked = new FiftyPick();
            picked.n = digits.length;
            picked.mark = mark;
            picked.rule = rule;
            picked.note = "近15 " + rule.r15 + "直 近" + TREND_LOOK + " " + rule.zx + "直" + rule.grp + "组 " + rule.body();
            picked.bets = fiftyTickets(digits, digits.length, rule);
            if (pl3) {
                plFiftyTrend = picked;
            } else {
                sdFiftyTrend = picked;
            }
            return picked;
        }
    }

    private static int trendMark(int[][] digits) {
        int end = digits.length;
        int mark = end;
        int from = Math.max(0, end - TREND_LOOK);
        for (int t = from; t < end; t++) {
            mark = mark * 1009 + code(digits[t]);
        }
        return mark;
    }

    /** 多套出号方法。下标和 ALGO_NAMES 对齐。 */
    private static final String[] ALGO_NAMES = {
            "热位30", "热位50衰减", "热位100衰减", "热位100宽",
            "冷位遗漏", "热冷50", "热冷100", "中等遗漏",
            "转移80", "转移150", "近号邻域", "和值带",
            "整体热6", "热位20", "热25冷25",
            "重邻孤", "位差", "和值跨度差", "五码组"
    };

    private static int[][][] makeMemo;
    private static int[][] makeMemoDigits;

    /** 同一份历史连续走期时记住各方法的票。 */
    public static void bindHistory(int[][] digits) {
        makeMemoDigits = digits;
        if (digits == null) {
            makeMemo = null;
        } else {
            makeMemo = new int[digits.length + 2][][];
        }
        sdFiftyShort = null;
        plFiftyShort = null;
        sdFiftyOlder = null;
        plFiftyOlder = null;
    }

    private static int[] makeAlgo(int id, int[][] digits, int end) {
        if (makeMemoDigits == digits && makeMemo != null && end >= 0 && end < makeMemo.length) {
            int[][] row = makeMemo[end];
            if (row != null && id >= 0 && id < row.length && row[id] != null) {
                return row[id];
            }
            int[] made = makeAlgoBody(id, digits, end);
            if (row == null) {
                row = new int[ALGO_NAMES.length][];
                makeMemo[end] = row;
            }
            if (id >= 0 && id < row.length) {
                row[id] = made;
            }
            return made;
        }
        return makeAlgoBody(id, digits, end);
    }

    private static int[] makeAlgoBody(int id, int[][] digits, int end) {
        return switch (id) {
            case 0 -> hotAlgo(digits, end, 30, 1, 5);
            case 1 -> hotAlgo(digits, end, 50, 0.92, 5);
            case 2 -> hotAlgo(digits, end, 100, 0.92, 5);
            case 3 -> hotAlgo(digits, end, 100, 1, 6);
            case 4 -> coldAlgo(digits, end, 5);
            case 5 -> mixAlgo(digits, end, 50, 0.92, 0.65);
            case 6 -> mixAlgo(digits, end, 100, 0.92, 0.5);
            case 7 -> midOmitAlgo(digits, end);
            case 8 -> markovAlgo(digits, end, 80);
            case 9 -> markovAlgo(digits, end, 150);
            case 10 -> neighborAlgo(digits, end);
            case 11 -> sumBandAlgo(digits, end);
            case 12 -> poolAlgo(digits, end, 6);
            case 13 -> hotAlgo(digits, end, 20, 0.85, 4);
            case 14 -> blendAlgo(digits, end);
            case 15 -> repeatGapAlgo(digits, end);
            case 16 -> posDiffAlgo(digits, end);
            case 17 -> sumSpanDiffAlgo(digits, end);
            case 18 -> fivePoolAlgo(digits, end);
            default -> hotAlgo(digits, end, 50, 0.92, 5);
        };
    }

    /** 每位分按数字下标存放。取出分最高的 take 注。 */
    private static int[] scoreTop(double[][] pos, int per, int take) {
        int[][] ord = new int[3][10];
        for (int p = 0; p < 3; p++) {
            orderDigits(pos[p], ord[p]);
        }
        int use = Math.min(8, Math.max(3, per));
        while (use < 8 && use * use * use < take) {
            use++;
        }
        int[] out = new int[take];
        topBySum(ord[0], pos[0], use, ord[1], pos[1], use, ord[2], pos[2], use, out);
        return out;
    }

    private static int[] hotAlgo(int[][] digits, int end, int window, double decay, int per) {
        return scoreTop(hotPos(digits, end, window, decay), per, NEW_OUT);
    }

    private static int[] coldAlgo(int[][] digits, int end, int per) {
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            for (int d = 0; d < 10; d++) {
                pos[p][d] = om[d];
            }
        }
        return scoreTop(pos, per, NEW_OUT);
    }

    private static int[] mixAlgo(int[][] digits, int end, int window, double decay, double hotWeight) {
        double[][] hot = hotPos(digits, end, window, decay);
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            double hm = 0;
            int cm = 1;
            for (int d = 0; d < 10; d++) {
                hm = Math.max(hm, hot[p][d]);
                cm = Math.max(cm, om[d]);
            }
            for (int d = 0; d < 10; d++) {
                double hn = hm > 0 ? hot[p][d] / hm : 0;
                pos[p][d] = hotWeight * hn + (1 - hotWeight) * (om[d] / (double) cm);
            }
        }
        return scoreTop(pos, 5, NEW_OUT);
    }

    /** 遗漏落在 4 到 16 期的号优先，刚开过和极冷都降权。 */
    private static int[] midOmitAlgo(int[][] digits, int end) {
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            for (int d = 0; d < 10; d++) {
                int gap = om[d];
                if (gap < 4) {
                    pos[p][d] = gap;
                } else if (gap <= 16) {
                    pos[p][d] = 20 + gap;
                } else {
                    pos[p][d] = Math.max(0, 24 - gap);
                }
            }
        }
        return scoreTop(pos, 5, NEW_OUT);
    }

    /** 上期同位数字之后，历史上接着开出的数字。 */
    private static int[] markovAlgo(int[][] digits, int end, int window) {
        double[][] pos = new double[3][10];
        if (end <= 1) {
            return hotAlgo(digits, end, 30, 1, 5);
        }
        int from = Math.max(1, end - window);
        for (int p = 0; p < 3; p++) {
            int prev = digits[end - 1][p];
            for (int t = from; t < end; t++) {
                if (digits[t - 1][p] == prev) {
                    pos[p][digits[t][p]]++;
                }
            }
        }
        return scoreTop(pos, 5, NEW_OUT);
    }

    /** 只在近窗出现最多的若干个数字里组号，不按位置分开统计。 */
    private static int[] poolAlgo(int[][] digits, int end, int keepDigits) {
        int[] cnt = new int[10];
        int from = Math.max(0, end - 40);
        for (int t = from; t < end; t++) {
            for (int p = 0; p < 3; p++) {
                cnt[digits[t][p]]++;
            }
        }
        int[] ord = new int[10];
        orderDigits(Arrays.stream(cnt).asDoubleStream().toArray(), ord);
        double[] row = new double[10];
        for (int i = 0; i < 10; i++) {
            row[i] = cnt[i];
        }
        boolean[] on = new boolean[10];
        for (int i = 0; i < keepDigits; i++) {
            on[ord[i]] = true;
        }
        int[] out = new int[NEW_OUT];
        int f = 0;
        int[] ranked = new int[1000];
        double[] scores = new double[1000];
        int n = 0;
        for (int a = 0; a < 10; a++) {
            if (!on[a]) {
                continue;
            }
            for (int b = 0; b < 10; b++) {
                if (!on[b]) {
                    continue;
                }
                for (int c = 0; c < 10; c++) {
                    if (!on[c]) {
                        continue;
                    }
                    ranked[n] = a * 100 + b * 10 + c;
                    scores[n] = row[a] + row[b] + row[c];
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[n];
        for (int i = 0; i < n; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (i, j) -> Double.compare(scores[j], scores[i]));
        boolean[] used = new boolean[1000];
        for (int i = 0; i < n && f < NEW_OUT; i++) {
            f = addPlain(out, used, f, ranked[ix[i]]);
        }
        return Arrays.copyOf(out, f);
    }

    /** 最近几期的组选全序和一位邻号，后面用热号补满。 */
    private static int[] neighborAlgo(int[][] digits, int end) {
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = 0;
        int from = Math.max(0, end - 8);
        for (int t = end - 1; t >= from; t--) {
            int id = code(digits[t]);
            f = addPerms(out, used, f, id);
            int h = id / 100;
            int ten = (id / 10) % 10;
            int u = id % 10;
            for (int d = -1; d <= 1; d += 2) {
                f = addPlain(out, used, f, ((h + d + 10) % 10) * 100 + ten * 10 + u);
                f = addPlain(out, used, f, h * 100 + ((ten + d + 10) % 10) * 10 + u);
                f = addPlain(out, used, f, h * 100 + ten * 10 + ((u + d + 10) % 10));
            }
        }
        int[] hot = hotAlgo(digits, end, 40, 0.92, 5);
        for (int id : hot) {
            if (f >= NEW_OUT) {
                break;
            }
            f = addPlain(out, used, f, id);
        }
        return Arrays.copyOf(out, f);
    }

    /** 热号里只留和值贴近近 30 期均值的号。 */
    private static int[] sumBandAlgo(int[][] digits, int end) {
        int from = Math.max(0, end - 30);
        int sum = 0;
        int n = 0;
        for (int t = from; t < end; t++) {
            sum += digits[t][0] + digits[t][1] + digits[t][2];
            n++;
        }
        double mean = n == 0 ? 13.5 : sum / (double) n;
        int[] wide = hotAlgo(digits, end, 50, 0.92, 7);
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int id : wide) {
                if (f >= NEW_OUT) {
                    break;
                }
                int s = id / 100 + (id / 10) % 10 + id % 10;
                if (pass == 0 && Math.abs(s - mean) > 4) {
                    continue;
                }
                f = addPlain(out, used, f, id);
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 和上期同一位置：重号、邻号、孤号。权重按近 40 期实际出现的多少来定。 */
    private static int[] repeatGapAlgo(int[][] digits, int end) {
        double[][] pos = new double[3][10];
        if (end < 2) {
            return midOmitAlgo(digits, end);
        }
        int[] kind = new int[3];
        int from = Math.max(1, end - 40);
        for (int t = from; t < end; t++) {
            for (int p = 0; p < 3; p++) {
                kind[relation(digits[t][p], digits[t - 1][p])]++;
            }
        }
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            int last = digits[end - 1][p];
            for (int d = 0; d < 10; d++) {
                int gap = om[d];
                double mid = gap >= 4 && gap <= 16 ? gap : gap * 0.25;
                pos[p][d] = kind[relation(d, last)] * 3.0 + mid;
            }
        }
        return scoreTop(pos, 5, NEW_OUT);
    }

    /** 每位相对上期的升降幅度，按近 40 期最常见的位差来排。 */
    private static int[] posDiffAlgo(int[][] digits, int end) {
        double[][] pos = new double[3][10];
        if (end < 2) {
            return midOmitAlgo(digits, end);
        }
        int[][] cnt = new int[3][19];
        int from = Math.max(1, end - 40);
        for (int t = from; t < end; t++) {
            for (int p = 0; p < 3; p++) {
                int delta = digits[t][p] - digits[t - 1][p];
                cnt[p][delta + 9]++;
            }
        }
        for (int p = 0; p < 3; p++) {
            int last = digits[end - 1][p];
            for (int d = 0; d < 10; d++) {
                int delta = d - last;
                pos[p][d] = cnt[p][delta + 9];
            }
        }
        return scoreTop(pos, 5, NEW_OUT);
    }

    /** 和值差、跨度差贴近近 30 期的平均变化，号码本身仍按中等遗漏排。 */
    private static int[] sumSpanDiffAlgo(int[][] digits, int end) {
        int[] base = midWide(digits, end, 160);
        if (end < 2) {
            return Arrays.copyOf(base, Math.min(NEW_OUT, base.length));
        }
        double sumDelta = 0;
        double spanDelta = 0;
        int n = 0;
        int from = Math.max(1, end - 30);
        for (int t = from; t < end; t++) {
            sumDelta += sumOf(code(digits[t])) - sumOf(code(digits[t - 1]));
            spanDelta += spanOf(code(digits[t])) - spanOf(code(digits[t - 1]));
            n++;
        }
        double meanSum = n == 0 ? 0 : sumDelta / n;
        double meanSpan = n == 0 ? 0 : spanDelta / n;
        int lastSum = sumOf(code(digits[end - 1]));
        int lastSpan = spanOf(code(digits[end - 1]));
        Integer[] ix = new Integer[base.length];
        for (int i = 0; i < base.length; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (a, b) -> {
            double da = diffCost(base[a], lastSum, lastSpan, meanSum, meanSpan);
            double db = diffCost(base[b], lastSum, lastSpan, meanSum, meanSpan);
            return Double.compare(da, db);
        });
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < ix.length && f < NEW_OUT; i++) {
            f = addPlain(out, used, f, base[ix[i]]);
        }
        return Arrays.copyOf(out, f);
    }

    /** 乐彩网常见的五码组：中等遗漏最高的 5 个数字里组 50 注。 */
    private static int[] fivePoolAlgo(int[][] digits, int end) {
        double[] heat = new double[10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            for (int d = 0; d < 10; d++) {
                int gap = om[d];
                heat[d] += gap >= 4 && gap <= 16 ? gap + 10 : gap * 0.2;
            }
        }
        int[] ord = new int[10];
        orderDigits(heat, ord);
        boolean[] on = new boolean[10];
        for (int i = 0; i < 5; i++) {
            on[ord[i]] = true;
        }
        int[] ids = new int[125];
        double[] scores = new double[125];
        int n = 0;
        for (int a = 0; a < 10; a++) {
            if (!on[a]) {
                continue;
            }
            for (int b = 0; b < 10; b++) {
                if (!on[b]) {
                    continue;
                }
                for (int c = 0; c < 10; c++) {
                    if (!on[c]) {
                        continue;
                    }
                    ids[n] = a * 100 + b * 10 + c;
                    scores[n] = heat[a] + heat[b] + heat[c];
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[n];
        for (int i = 0; i < n; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (i, j) -> Double.compare(scores[j], scores[i]));
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < n && f < NEW_OUT; i++) {
            f = addPlain(out, used, f, ids[ix[i]]);
        }
        return Arrays.copyOf(out, f);
    }

    private static int relation(int digit, int last) {
        if (digit == last) {
            return 2;
        }
        int diff = Math.abs(digit - last);
        if (diff == 1 || diff == 9) {
            return 1;
        }
        return 0;
    }

    private static int sumOf(int id) {
        return id / 100 + (id / 10) % 10 + id % 10;
    }

    private static int spanOf(int id) {
        int a = id / 100;
        int b = (id / 10) % 10;
        int c = id % 10;
        return Math.max(a, Math.max(b, c)) - Math.min(a, Math.min(b, c));
    }

    private static double diffCost(int id, int lastSum, int lastSpan, double meanSum, double meanSpan) {
        return Math.abs((sumOf(id) - lastSum) - meanSum) + Math.abs((spanOf(id) - lastSpan) - meanSpan) * 1.5;
    }

    private static int[] midWide(int[][] digits, int end, int take) {
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            for (int d = 0; d < 10; d++) {
                int gap = om[d];
                if (gap < 4) {
                    pos[p][d] = gap;
                } else if (gap <= 16) {
                    pos[p][d] = 20 + gap;
                } else {
                    pos[p][d] = Math.max(0, 24 - gap);
                }
            }
        }
        return scoreTop(pos, 8, take);
    }

    /** 前 25 注热号，后 25 注冷号。 */
    private static int[] blendAlgo(int[][] digits, int end) {
        int[] hot = hotAlgo(digits, end, 50, 0.92, 5);
        int[] cold = coldAlgo(digits, end, 5);
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < hot.length && f < 25; i++) {
            f = addPlain(out, used, f, hot[i]);
        }
        for (int id : cold) {
            if (f >= NEW_OUT) {
                break;
            }
            f = addPlain(out, used, f, id);
        }
        for (int id : hot) {
            if (f >= NEW_OUT) {
                break;
            }
            f = addPlain(out, used, f, id);
        }
        return Arrays.copyOf(out, f);
    }

    /** 用开奖前的数据重走近 500 期。直选多的方法留下，直选相同再留组选多的。 */
    private static int chooseAlgo(int[][] digits, int end) {
        int from = Math.max(80, end - NEW_BACK);
        int recentFrom = end - Math.min(NEW_RECENT, end - from);
        int best = 0;
        int bestZ = -1;
        int bestG = -1;
        int bestR = -1;
        for (int id = 0; id < ALGO_NAMES.length; id++) {
            int z = 0;
            int g = 0;
            int r = 0;
            for (int t = from; t < end; t++) {
                int[] bets = makeAlgo(id, digits, t);
                int draw = code(digits[t]);
                boolean direct = has(bets, draw);
                if (direct) {
                    z++;
                }
                if (direct || groupHit(bets, draw)) {
                    g++;
                }
                if (t >= recentFrom && direct) {
                    r++;
                }
            }
            if (z > bestZ || (z == bestZ && g > bestG) || (z == bestZ && g == bestG && r > bestR)) {
                best = id;
                bestZ = z;
                bestG = g;
                bestR = r;
            }
        }
        return best;
    }

    private static void printAlgos(String name, int[][] digits) {
        int end = digits.length;
        int from = Math.max(80, end - NEW_BACK);
        int recentFrom = end - Math.min(NEW_RECENT, end - from);
        System.out.println(name + " 近" + (end - from) + "期走期，50注");
        int best = 0;
        int bestZ = -1;
        int bestG = -1;
        for (int id = 0; id < ALGO_NAMES.length; id++) {
            int z = 0;
            int g = 0;
            int r = 0;
            int rg = 0;
            for (int t = from; t < end; t++) {
                int[] bets = makeAlgo(id, digits, t);
                int draw = code(digits[t]);
                boolean direct = has(bets, draw);
                boolean group = direct || groupHit(bets, draw);
                if (direct) {
                    z++;
                }
                if (group) {
                    g++;
                }
                if (t >= recentFrom) {
                    if (direct) {
                        r++;
                    }
                    if (group) {
                        rg++;
                    }
                }
            }
            System.out.println(String.format(Locale.ROOT, "%s 近500 %d直%d组 近15 %d直%d组",
                    ALGO_NAMES[id], z, g, r, rg));
            if (z > bestZ || (z == bestZ && g > bestG)) {
                best = id;
                bestZ = z;
                bestG = g;
            }
        }
        System.out.println(name + " 原方法 " + ALGO_NAMES[best] + " " + csv(makeAlgo(best, digits, end)));
        blendLog = true;
        Blend blend = blendAt(digits, end, name.contains("排列"));
        System.out.println(name + " 调整后 " + blend.note);
        System.out.println(name + " 下一期 " + csv(blend.bets));
    }

    private static final class Blend {
        int[] bets;
        String note;
        int baseId;
        int recentId;
        /** 插在长期方法和尾部方法之间。没有时为 -1。 */
        int midId = -1;
        int keep;
        int keepMid;
    }

    /** 一组混合票在近 500 期上的直选、组选。 */
    private static final class MixPick {
        int head;
        int fill;
        int keep;
        int z;
        int g;
        int r;
        int rg;
        int z30;
        int g30;
        /** 来自长期方法的注数。3D 在近期不降的时候优先少留这些。 */
        int farKeep;
        /** 插在头尾之间的方法。没有时为 -1。 */
        int mid = -1;
        int keepMid;
        /** 最近两期开奖号出现在上一期票里的期数。 */
        int prevHit;
        /** 最近两期开奖号出现在当期票里的期数。 */
        int sameHit;

        MixPick copy() {
            MixPick m = new MixPick();
            m.head = head;
            m.fill = fill;
            m.keep = keep;
            m.z = z;
            m.g = g;
            m.r = r;
            m.rg = rg;
            m.z30 = z30;
            m.g30 = g30;
            m.farKeep = farKeep;
            m.mid = mid;
            m.keepMid = keepMid;
            m.prevHit = prevHit;
            m.sameHit = sameHit;
            return m;
        }
    }

    /** 福彩3D 换近期方法时，近 500 期直选最多放掉的期数。 */
    private static final int SD_ZX_DROP = 6;
    /** 福彩3D 换近期方法时，近 500 期直选+组选最多放掉的期数。 */
    private static final int SD_GRP_DROP = 8;
    private static boolean blendLog;
    /** 按近几期预测和开奖的差距平移本期号码。关掉时就是原来的 50 注。 */
    private static boolean dynamicBias = true;

    public static void setDynamicBias(boolean on) {
        dynamicBias = on;
        sdFiftyShort = null;
        plFiftyShort = null;
        sdFiftyOlder = null;
        plFiftyOlder = null;
    }

    /**
     * 先按近 500 期直选、组选留下长期方法，直选和组选都不下降时再用近 15 期更好的方法换尾部。
     * 福彩3D 可以少留这套长期票里离当期远的注，把空位换成近期规律更贴的方法；
     * 近 500 期直选最多少 {@link #SD_ZX_DROP} 期，直选+组选最多少 {@link #SD_GRP_DROP} 期。
     * 排列三直选和直选+组选都不降低。最近两期开奖号都要能在上一期票里找到；
     * 两两混合盖不住时，把盖住缺期的方法按小段插在中间，并且整窗直选、组选仍不降低。
     */
    private static Blend blendAt(int[][] digits, int end, boolean pl3) {
        int from = Math.max(80, end - NEW_BACK);
        int len = end - from;
        int nAlgo = ALGO_NAMES.length;
        int[] draws = new int[len];
        int[][][] tickets = new int[len][nAlgo][];
        for (int i = 0; i < len; i++) {
            draws[i] = code(digits[from + i]);
            for (int a = 0; a < nAlgo; a++) {
                tickets[i][a] = makeAlgo(a, digits, from + i);
            }
        }
        int[] buf = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int recent15 = Math.max(0, len - NEW_RECENT);
        int recent30 = Math.max(0, len - 30);
        int far = bestLongAlgo(tickets, draws, buf, used);
        MixPick floor = strictFloor(tickets, draws, far, recent15, recent30, buf, used);
        floor.prevHit = countPrevHit(tickets, draws, floor, buf, used);
        floor.sameHit = countSameHit(tickets, draws, floor, buf, used);
        MixPick best = floor;
        List<MixPick> shown = blendLog ? new ArrayList<>() : null;
        int[] keeps = {48, 45, 42, 40, 35, 30, 25, 20, 15, 10, 5};
        MixPick covered = null;
        MixPick bothPrev = null;
        for (int head = 0; head < nAlgo; head++) {
            for (int fill = 0; fill < nAlgo; fill++) {
                if (fill == head) {
                    continue;
                }
                if (!pl3 && head != far && fill != far) {
                    continue;
                }
                for (int keep : keeps) {
                    MixPick pick = scoreMix(tickets, draws, head, fill, keep, far, recent15, recent30, buf, used);
                    boolean holdLong = pick.z >= floor.z && pick.g >= floor.g;
                    if (pl3) {
                        pick.prevHit = countPrevHit(tickets, draws, pick, buf, used);
                        pick.sameHit = countSameHit(tickets, draws, pick, buf, used);
                        if (holdLong && (covered == null || pick.prevHit > covered.prevHit
                                || (pick.prevHit == covered.prevHit && betterMix(pick, covered, true)))) {
                            covered = pick.copy();
                        }
                        if (pick.prevHit >= 2 && (bothPrev == null || pick.g > bothPrev.g
                                || (pick.g == bothPrev.g && pick.z > bothPrev.z)
                                || (pick.g == bothPrev.g && pick.z == bothPrev.z && betterMix(pick, bothPrev, true)))) {
                            bothPrev = pick.copy();
                        }
                    }
                    if (!acceptMix(pick, floor, pl3)) {
                        continue;
                    }
                    if (!pl3) {
                        pick.prevHit = countPrevHit(tickets, draws, pick, buf, used);
                        pick.sameHit = countSameHit(tickets, draws, pick, buf, used);
                    }
                    if (pl3 && !keepsPl3Hits(pick, floor)) {
                        continue;
                    }
                    if (shown != null) {
                        keepShown(shown, pick, pl3);
                    }
                    if (betterMix(pick, best, pl3) && (!pl3 || keepsPl3Hits(pick, floor))) {
                        best = pick;
                    }
                }
            }
        }
        if (pl3 && covered != null && covered.prevHit >= 2 && covered.prevHit > floor.prevHit
                && (best.prevHit < 2)) {
            best = covered;
        }
        if (pl3 && best.prevHit < 2) {
            MixPick lifted = liftPrevCoverage(tickets, draws, best, floor, recent15, recent30, buf, used);
            if (lifted != null) {
                best = lifted;
            }
        }
        if (blendLog) {
            String name = pl3 ? "排列三" : "福彩3D";
            System.out.println(name + " 现行 " + mixText(floor, len) + " 上期找到" + floor.prevHit
                    + " 当期找到" + floor.sameHit);
            if (shown != null) {
                for (MixPick pick : shown) {
                    System.out.println(name + " 候选 " + mixText(pick, len) + " 上期找到" + pick.prevHit
                            + " 当期找到" + pick.sameHit);
                }
            }
            if (covered != null) {
                System.out.println(name + " 上期覆盖 " + mixText(covered, len) + " 上期找到" + covered.prevHit
                        + " 当期找到" + covered.sameHit);
            }
            if (bothPrev != null) {
                System.out.println(name + " 两期都在上期 " + mixText(bothPrev, len) + " 上期找到" + bothPrev.prevHit
                        + " 当期找到" + bothPrev.sameHit);
            }
            if (pl3) {
                printPrevAlgos(tickets, draws);
                System.out.println(name + " 调整 " + mixText(best, len) + " 上期找到" + best.prevHit
                        + " 当期找到" + best.sameHit);
            }
        }
        Blend blend = new Blend();
        blend.baseId = best.head;
        blend.recentId = best.fill;
        blend.midId = best.mid;
        blend.keep = best.keep;
        blend.keepMid = best.keepMid;
        int[] bets = blendTickets(blend, digits, end);
        int[] bias = dynamicBias ? fitDigitBias(tickets, draws, best, buf, used) : new int[]{0, 0, 0};
        blend.bets = shiftBets(bets, bias);
        blend.note = "近15 " + best.r + "直" + best.rg + "组 近" + len
                + " " + best.z + "直" + best.g + "组 保留" + best.keep + "注" + ALGO_NAMES[best.head]
                + (best.mid >= 0 ? "+" + best.keepMid + "注" + ALGO_NAMES[best.mid] : "")
                + (best.fill == best.head ? "" : "+" + ALGO_NAMES[best.fill])
                + " 偏差" + bias[0] + "," + bias[1] + "," + bias[2];
        return blend;
    }

    /** 近 500 期直选最多、直选相同再比组选，当作不能整段丢掉的长期方法。 */
    private static int bestLongAlgo(int[][][] tickets, int[] draws, int[] buf, boolean[] used) {
        int best = 0;
        int bestZ = -1;
        int bestG = -1;
        for (int a = 0; a < tickets[0].length; a++) {
            MixPick pure = scoreMix(tickets, draws, a, a, NEW_OUT, a, 0, 0, buf, used);
            if (pure.z > bestZ || (pure.z == bestZ && pure.g > bestG)) {
                best = a;
                bestZ = pure.z;
                bestG = pure.g;
            }
        }
        return best;
    }

    /** 直选、组选都不下降，近 15 期直选或组选更高才换尾部。这是优化前的底。 */
    private static MixPick strictFloor(int[][][] tickets, int[] draws, int far, int recent15, int recent30,
                                       int[] buf, boolean[] used) {
        MixPick pure = scoreMix(tickets, draws, far, far, NEW_OUT, far, recent15, recent30, buf, used);
        MixPick floor = pure;
        for (int other = 0; other < tickets[0].length; other++) {
            if (other == far) {
                continue;
            }
            for (int keep : new int[]{40, 30}) {
                MixPick pick = scoreMix(tickets, draws, far, other, keep, far, recent15, recent30, buf, used);
                if (pick.z < pure.z || pick.g < pure.g) {
                    continue;
                }
                if (pick.r > floor.r || (pick.r == floor.r && pick.rg > floor.rg)) {
                    floor = pick;
                }
            }
        }
        return floor;
    }

    private static MixPick scoreMix(int[][][] tickets, int[] draws, int head, int fill, int keep, int far,
                                    int recent15, int recent30, int[] buf, boolean[] used) {
        MixPick pick = new MixPick();
        pick.head = head;
        pick.fill = fill;
        pick.keep = keep;
        pick.farKeep = head == far ? Math.min(keep, NEW_OUT) : Math.max(0, NEW_OUT - keep);
        int len = draws.length;
        for (int i = 0; i < len; i++) {
            int n = mixInto(tickets[i][head], tickets[i][fill], keep, buf, used);
            boolean direct = containsId(buf, n, draws[i]);
            boolean grouped = direct || containsGroup(buf, n, draws[i]);
            if (direct) {
                pick.z++;
            }
            if (grouped) {
                pick.g++;
            }
            if (i >= recent30) {
                if (direct) {
                    pick.z30++;
                }
                if (grouped) {
                    pick.g30++;
                }
            }
            if (i >= recent15) {
                if (direct) {
                    pick.r++;
                }
                if (grouped) {
                    pick.rg++;
                }
            }
        }
        return pick;
    }

    /** 3D 要近期更好，并且整窗命中少掉的期数停在限额内。排列三整窗直选、组选都不能少。 */
    private static boolean acceptMix(MixPick pick, MixPick floor, boolean pl3) {
        if (pl3) {
            return pick.z >= floor.z && pick.g >= floor.g
                    && (pick.r > floor.r || pick.rg > floor.rg || pick.z > floor.z || pick.g > floor.g
                    || pick.z30 > floor.z30 || pick.g30 > floor.g30);
        }
        if (pick.z < floor.z - SD_ZX_DROP || pick.g < floor.g - SD_GRP_DROP) {
            return false;
        }
        if (pick.g30 < floor.g30 - 2) {
            return false;
        }
        return pick.rg > floor.rg || (pick.rg == floor.rg && pick.r > floor.r);
    }

    /** 排列三最近两期已经在上一期票里、或在当期票里的，优化后都要留住。 */
    private static boolean keepsPl3Hits(MixPick pick, MixPick floor) {
        if (floor.prevHit >= 2 && pick.prevHit < 2) {
            return false;
        }
        return floor.sameHit < 2 || pick.sameHit >= 2;
    }

    private static boolean betterMix(MixPick pick, MixPick floor, boolean pl3) {
        if (pl3) {
            if (pick.r != floor.r) {
                return pick.r > floor.r;
            }
            if (pick.rg != floor.rg) {
                return pick.rg > floor.rg;
            }
            if (pick.z != floor.z) {
                return pick.z > floor.z;
            }
            if (pick.g != floor.g) {
                return pick.g > floor.g;
            }
            if (pick.z30 != floor.z30) {
                return pick.z30 > floor.z30;
            }
            return pick.g30 > floor.g30;
        }
        if (pick.rg != floor.rg) {
            return pick.rg > floor.rg;
        }
        if (pick.r != floor.r) {
            return pick.r > floor.r;
        }
        if (pick.g30 != floor.g30) {
            return pick.g30 > floor.g30;
        }
        if (pick.z30 != floor.z30) {
            return pick.z30 > floor.z30;
        }
        if (pick.g != floor.g) {
            return pick.g > floor.g;
        }
        if (pick.z != floor.z) {
            return pick.z > floor.z;
        }
        return pick.farKeep < floor.farKeep;
    }

    private static void keepShown(List<MixPick> top, MixPick pick, boolean pl3) {
        MixPick copy = pick.copy();
        int at = 0;
        while (at < top.size() && !betterMix(copy, top.get(at), pl3)) {
            at++;
        }
        top.add(at, copy);
        if (top.size() > 8) {
            top.remove(top.size() - 1);
        }
    }

    private static String mixText(MixPick pick, int len) {
        return "近15 " + pick.r + "直" + pick.rg + "组 近30 " + pick.z30 + "直" + pick.g30
                + "组 近" + len + " " + pick.z + "直" + pick.g + "组 保留" + pick.keep + "注"
                + ALGO_NAMES[pick.head]
                + (pick.mid >= 0 ? "+" + pick.keepMid + "注" + ALGO_NAMES[pick.mid] : "")
                + (pick.fill == pick.head ? "" : "+" + ALGO_NAMES[pick.fill])
                + " 远注" + pick.farKeep;
    }

    /**
     * 两两混合盖不住最近两期时，把能盖住缺期的方法插进中间。
     * 只留下近 500 期直选、组选都不低于现行的插法。
     */
    private static MixPick liftPrevCoverage(int[][][] tickets, int[] draws, MixPick base, MixPick floor,
                                            int recent15, int recent30, int[] buf, boolean[] used) {
        int len = draws.length;
        boolean[] donor = new boolean[tickets[0].length];
        int missing = 0;
        for (int k = 0; k < 2; k++) {
            int drawAt = len - 1 - k;
            int ticketAt = drawAt - 1;
            if (ticketAt < 0) {
                continue;
            }
            int n = mix3Into(tickets[ticketAt][base.head], null, tickets[ticketAt][base.fill],
                    base.keep, 0, buf, used);
            if (containsGroup(buf, n, draws[drawAt])) {
                continue;
            }
            missing++;
            for (int a = 0; a < donor.length; a++) {
                if (a == base.head || a == base.fill) {
                    continue;
                }
                int[] ids = tickets[ticketAt][a];
                int count = ids == null ? 0 : ids.length;
                if (containsGroup(ids, count, draws[drawAt])) {
                    donor[a] = true;
                }
            }
        }
        if (missing == 0) {
            return null;
        }
        MixPick found = null;
        int[] keepBases = {40, 35, 32, 30, 28, 25, 22, 20, 15, 10};
        int[] keepMids = {40, 30, 25, 20, 15, 12, 10, 8, 6, 5, 3};
        for (int a = 0; a < donor.length; a++) {
            if (!donor[a]) {
                continue;
            }
            for (int keepBase : keepBases) {
                for (int keepMid : keepMids) {
                    if (keepBase + keepMid > NEW_OUT) {
                        continue;
                    }
                    MixPick pick = scoreMix3(tickets, draws, base.head, a, base.fill, keepBase, keepMid,
                            recent15, recent30, buf, used);
                    if (pick.z < floor.z || pick.g < floor.g) {
                        continue;
                    }
                    pick.prevHit = countPrevHit(tickets, draws, pick, buf, used);
                    if (pick.prevHit < 2) {
                        continue;
                    }
                    pick.sameHit = countSameHit(tickets, draws, pick, buf, used);
                    if (found == null || betterMix(pick, found, true)) {
                        found = pick;
                    }
                }
            }
        }
        return found;
    }

    private static MixPick scoreMix3(int[][][] tickets, int[] draws, int head, int mid, int fill,
                                     int keep, int keepMid, int recent15, int recent30, int[] buf, boolean[] used) {
        MixPick pick = new MixPick();
        pick.head = head;
        pick.mid = mid;
        pick.fill = fill;
        pick.keep = keep;
        pick.keepMid = keepMid;
        pick.farKeep = keep;
        int len = draws.length;
        for (int i = 0; i < len; i++) {
            int n = mix3Into(tickets[i][head], tickets[i][mid], tickets[i][fill], keep, keepMid, buf, used);
            boolean direct = containsId(buf, n, draws[i]);
            boolean grouped = direct || containsGroup(buf, n, draws[i]);
            if (direct) {
                pick.z++;
            }
            if (grouped) {
                pick.g++;
            }
            if (i >= recent30) {
                if (direct) {
                    pick.z30++;
                }
                if (grouped) {
                    pick.g30++;
                }
            }
            if (i >= recent15) {
                if (direct) {
                    pick.r++;
                }
                if (grouped) {
                    pick.rg++;
                }
            }
        }
        return pick;
    }

    /** 最近两期开奖号分别落在哪些方法的上一期票里。只在回测打印时用。 */
    private static void printPrevAlgos(int[][][] tickets, int[] draws) {
        int len = draws.length;
        for (int k = 0; k < 2; k++) {
            int drawAt = len - 1 - k;
            int ticketAt = drawAt - 1;
            if (ticketAt < 0) {
                continue;
            }
            StringBuilder line = new StringBuilder();
            line.append("排列三 开奖").append(String.format(Locale.ROOT, "%03d", draws[drawAt])).append(" 上一期组选:");
            int directN = 0;
            for (int a = 0; a < tickets[ticketAt].length; a++) {
                int[] ids = tickets[ticketAt][a];
                int n = ids == null ? 0 : ids.length;
                boolean grouped = containsGroup(ids, n, draws[drawAt]);
                boolean direct = containsId(ids, n, draws[drawAt]);
                if (direct) {
                    directN++;
                }
                if (grouped) {
                    line.append(' ').append(ALGO_NAMES[a]).append(direct ? "(直)" : "");
                }
            }
            line.append(" 直选方法数").append(directN);
            System.out.println(line);
        }
    }

    /** 最近两期的开奖号，是否出现在各自上一期开出的票里。 */
    private static int countPrevHit(int[][][] tickets, int[] draws, MixPick pick, int[] buf, boolean[] used) {
        int n = 0;
        int len = draws.length;
        for (int k = 0; k < 2; k++) {
            int drawAt = len - 1 - k;
            int ticketAt = drawAt - 1;
            if (ticketAt < 0) {
                continue;
            }
            int count = mix3Into(tickets[ticketAt][pick.head],
                    pick.mid >= 0 ? tickets[ticketAt][pick.mid] : null,
                    tickets[ticketAt][pick.fill], pick.keep, pick.keepMid, buf, used);
            if (containsGroup(buf, count, draws[drawAt])) {
                n++;
            }
        }
        return n;
    }

    /** 最近两期的开奖号，是否出现在当期票里。 */
    private static int countSameHit(int[][][] tickets, int[] draws, MixPick pick, int[] buf, boolean[] used) {
        int n = 0;
        int len = draws.length;
        for (int k = 0; k < 2; k++) {
            int at = len - 1 - k;
            if (at < 0) {
                continue;
            }
            int count = mix3Into(tickets[at][pick.head],
                    pick.mid >= 0 ? tickets[at][pick.mid] : null,
                    tickets[at][pick.fill], pick.keep, pick.keepMid, buf, used);
            if (containsGroup(buf, count, draws[at])) {
                n++;
            }
        }
        return n;
    }

    private static boolean containsId(int[] ids, int n, int id) {
        for (int i = 0; i < n; i++) {
            if (ids[i] == id) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsGroup(int[] ids, int n, int id) {
        int g = groupKey(id);
        for (int i = 0; i < n; i++) {
            if (groupKey(ids[i]) == g) {
                return true;
            }
        }
        return false;
    }

    /** byDirect 为真时按窗口直选、组选选；否则在直选不少于 base 的方法里，按近 15 期直选、组选选。 */
    private static int pickWindow(boolean[][] zx, boolean[][] grp, int from, int to, boolean byDirect, int base) {
        int baseZ = countFlag(zx, base, from, to);
        int recentFrom = Math.max(from, to - NEW_RECENT);
        int best = base;
        int bestZ = byDirect ? -1 : baseZ;
        int bestG = -1;
        int bestR = byDirect ? -1 : countFlag(zx, base, recentFrom, to);
        int bestRg = byDirect ? -1 : countFlag(grp, base, recentFrom, to);
        for (int a = 0; a < zx[0].length; a++) {
            int z = countFlag(zx, a, from, to);
            int g = countFlag(grp, a, from, to);
            if (byDirect) {
                if (z > bestZ || (z == bestZ && g > bestG)) {
                    best = a;
                    bestZ = z;
                    bestG = g;
                }
                continue;
            }
            if (z < baseZ) {
                continue;
            }
            int r = countFlag(zx, a, recentFrom, to);
            int rg = countFlag(grp, a, recentFrom, to);
            if (r > bestR || (r == bestR && rg > bestRg)) {
                best = a;
                bestR = r;
                bestRg = rg;
            }
        }
        return best;
    }

    private static int countFlag(boolean[][] flags, int algo, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++) {
            if (flags[i][algo]) {
                n++;
            }
        }
        return n;
    }

    private static int[] blendTickets(Blend blend, int[][] digits, int end) {
        int[] mid = blend.midId >= 0 ? makeAlgo(blend.midId, digits, end) : null;
        return mixBets(makeAlgo(blend.baseId, digits, end), mid, makeAlgo(blend.recentId, digits, end),
                blend.keep, blend.keepMid);
    }

    private static int[] mixBets(int[] base, int[] extra, int keepBase) {
        return mixBets(base, null, extra, keepBase, 0);
    }

    private static int[] mixBets(int[] base, int[] mid, int[] extra, int keepBase, int keepMid) {
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = mix3Into(base, mid, extra, keepBase, keepMid, out, used);
        return Arrays.copyOf(out, f);
    }

    /** 和 mixBets 同一套填法，写进已有数组，避免选规则时反复分配。 */
    private static int mixInto(int[] base, int[] extra, int keepBase, int[] out, boolean[] used) {
        return mix3Into(base, null, extra, keepBase, 0, out, used);
    }

    /** 先留长期方法，再留一小段补上期的方法，剩下用近期方法填满。 */
    private static int mix3Into(int[] base, int[] mid, int[] extra, int keepBase, int keepMid,
                                int[] out, boolean[] used) {
        Arrays.fill(used, false);
        int f = 0;
        f = takeMix(base, keepBase, out, used, f);
        if (mid != null && keepMid > 0) {
            f = takeMix(mid, keepMid, out, used, f);
        }
        if ((keepBase < NEW_OUT) && extra != null) {
            for (int id : extra) {
                if (f >= NEW_OUT) {
                    break;
                }
                f = putMix(out, used, f, id);
            }
        }
        f = takeRest(base, out, used, f);
        if (mid != null) {
            f = takeRest(mid, out, used, f);
        }
        return f;
    }

    private static int takeMix(int[] src, int keep, int[] out, boolean[] used, int f) {
        int n = Math.min(Math.max(0, keep), src == null ? 0 : src.length);
        for (int i = 0; i < n && f < NEW_OUT; i++) {
            f = putMix(out, used, f, src[i]);
        }
        return f;
    }

    private static int takeRest(int[] src, int[] out, boolean[] used, int f) {
        if (src == null) {
            return f;
        }
        for (int id : src) {
            if (f >= NEW_OUT) {
                break;
            }
            f = putMix(out, used, f, id);
        }
        return f;
    }

    /**
     * 近 5 期、近 15 期各算一遍预测号和开奖的差距。
     * 某一位上多数期的差距同号，才采用这些差距的中位值。方向不一致就不平移。
     */
    private static int[] fitDigitBias(int[][][] tickets, int[] draws, MixPick best, int[] buf, boolean[] used) {
        int len = draws.length;
        int from15 = Math.max(0, len - 15);
        int from5 = Math.max(0, len - 5);
        int n15 = len - from15;
        if (n15 <= 0) {
            return new int[]{0, 0, 0};
        }
        int[][] err = new int[n15][3];
        int miss5 = 0;
        int miss15 = 0;
        for (int i = from15; i < len; i++) {
            int n = mix3Into(tickets[i][best.head],
                    best.mid >= 0 ? tickets[i][best.mid] : null,
                    tickets[i][best.fill], best.keep, best.keepMid, buf, used);
            int[] one = closestError(buf, n, draws[i]);
            int at = i - from15;
            err[at][0] = one[0];
            err[at][1] = one[1];
            err[at][2] = one[2];
            boolean miss = one[0] != 0 || one[1] != 0 || one[2] != 0;
            if (miss) {
                miss15++;
                if (i >= from5) {
                    miss5++;
                }
            }
        }
        int n5 = len - from5;
        double missRate = Math.max(n5 == 0 ? 0 : miss5 / (double) n5, n15 == 0 ? 0 : miss15 / (double) n15);
        int[] bias = new int[3];
        if (missRate <= 0) {
            return bias;
        }
        for (int p = 0; p < 3; p++) {
            bias[p] = agreedBias(err, from5 - from15, p, missRate);
        }
        return bias;
    }

    /** 差距同号的期数达到由未中比例决定的门槛时，取这些差距的中位值。 */
    private static int agreedBias(int[][] err, int recent5At, int pos, double missRate) {
        int n = err.length;
        int from = missRate >= 0.8 && recent5At > 0 ? recent5At : 0;
        int posN = 0;
        int negN = 0;
        int[] values = new int[n];
        int count = 0;
        for (int i = from; i < n; i++) {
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
        java.util.Arrays.sort(same, 0, m);
        return same[m / 2];
    }

    /** 这套票里离开奖最近的一注，每位差多少。差按环绕的 -5 到 5 算。 */
    private static int[] closestError(int[] bets, int n, int draw) {
        int d0 = draw / 100;
        int d1 = (draw / 10) % 10;
        int d2 = draw % 10;
        int bestL1 = Integer.MAX_VALUE;
        int[] best = new int[]{0, 0, 0};
        for (int i = 0; i < n; i++) {
            int id = bets[i];
            int e0 = circDigit(d0 - id / 100);
            int e1 = circDigit(d1 - (id / 10) % 10);
            int e2 = circDigit(d2 - id % 10);
            int l1 = Math.abs(e0) + Math.abs(e1) + Math.abs(e2);
            if (l1 < bestL1) {
                bestL1 = l1;
                best = new int[]{e0, e1, e2};
            }
        }
        return best;
    }

    private static int circDigit(int delta) {
        int d = delta % 10;
        if (d > 5) {
            d -= 10;
        } else if (d < -5) {
            d += 10;
        }
        return d;
    }

    private static boolean shiftedHit(int[] bets, int draw, int[] shift) {
        if (bets == null) {
            return false;
        }
        for (int id : bets) {
            if (shiftId(id, shift) == draw) {
                return true;
            }
        }
        return false;
    }

    private static int shiftId(int id, int[] shift) {
        int a = (id / 100 + shift[0] + 100) % 10;
        int b = ((id / 10) % 10 + shift[1] + 100) % 10;
        int c = (id % 10 + shift[2] + 100) % 10;
        return a * 100 + b * 10 + c;
    }

    /** 按偏差平移，重复的空位用原号补回。 */
    private static int[] shiftBets(int[] bets, int[] shift) {
        if (bets == null || shift == null || (shift[0] == 0 && shift[1] == 0 && shift[2] == 0)) {
            return bets;
        }
        int[] out = new int[NEW_OUT];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int id : bets) {
            if (f >= NEW_OUT) {
                break;
            }
            f = putMix(out, used, f, shiftId(id, shift));
        }
        for (int id : bets) {
            if (f >= NEW_OUT) {
                break;
            }
            f = putMix(out, used, f, id);
        }
        return Arrays.copyOf(out, f);
    }

    private static int putMix(int[] out, boolean[] used, int f, int id) {
        if (id < 0 || id >= used.length || used[id]) {
            return f;
        }
        used[id] = true;
        out[f] = id;
        return f + 1;
    }

    /**
     * 合并后的三码。50 注全部由选出的规则排出来。
     * 近 15 期直选多的优先；打平比近 500 期直选；再打平比近 500 期直选+组选。
     */
    private static int[] nearSanma(int[][] digits, int end, boolean pl3) {
        if (end < 40) {
            return clipSanma(base20(digits, end, pl3));
        }
        int mark = shortMark(digits, end);
        FiftyPick cached = cachedFifty(end, mark, pl3);
        if (cached != null) {
            rememberShort(pl3, cached.note);
            return cached.bets;
        }
        Object lock = pl3 ? PL_SHORT_LOCK : SD_SHORT_LOCK;
        synchronized (lock) {
            cached = cachedFifty(end, mark, pl3);
            if (cached != null) {
                rememberShort(pl3, cached.note);
                return cached.bets;
            }
            Blend blend = blendAt(digits, end, pl3);
            int[] now = blend.bets;
            String note = blend.note;
            rememberShort(pl3, note);
            FiftyPick picked = new FiftyPick();
            picked.n = end;
            picked.mark = mark;
            picked.note = note;
            picked.bets = now;
            if (pl3) {
                plFiftyOlder = plFiftyShort;
                plFiftyShort = picked;
            } else {
                sdFiftyOlder = sdFiftyShort;
                sdFiftyShort = picked;
            }
            return now;
        }
    }

    /** 最近两次出票都留着，本期 50 和上一期 50 不用各算一遍。 */
    private static FiftyPick cachedFifty(int end, int mark, boolean pl3) {
        FiftyPick cache = pl3 ? plFiftyShort : sdFiftyShort;
        if (cache != null && cache.n == end && cache.mark == mark && cache.bets != null) {
            return cache;
        }
        FiftyPick older = pl3 ? plFiftyOlder : sdFiftyOlder;
        if (older != null && older.n == end && older.mark == mark && older.bets != null) {
            return older;
        }
        return null;
    }

    /**
     * 前 15 注与改法之前相同。后 5 注跟着近期开奖变，不替换已中直选。
     * 排列三近期离热号远，补冷号；福彩3D 三位都偏窄，补外扩。
     * 大趋势里，3D 补同号的另一序。排列三这套热冷各半 200 的后 5 注改成近 20 期热号，
     * 和值贴均值上下 4 点，近期全奇全偶或全大全小不占多数时去掉这类形态。
     */
    private static int[] issuedTickets(int[][] digits, int end, boolean pl3, TenRule rule) {
        int[] core = clipTo(tenTickets(digits, end, pl3, rule), TREND_OUT);
        int[] extra = extraFive(digits, end, pl3, rule, core, supplementMode(pl3, rule));
        if (pl3TrendExpert(rule)) {
            extra = reserveExtra(core, expertPool(digits, end, 20, 4, 0, 9, true, false, false), extra, 5);
        }
        return joinBets(core, extra);
    }

    /** 只作用在已经备份、并且回测超过原直选的排列三大趋势规则上。短周期和其他规则不动。 */
    private static boolean pl3TrendExpert(TenRule rule) {
        return rule != null && rule.kind == 9 && rule.window == 200
                && rule.a == 2 && rule.b == 5 && rule.c == 5
                && rule.pos == 1 && rule.delta == 1
                && rule.cut == 2 && rule.fresh == 0
                && Math.abs(rule.decay - 1) < 0.0001;
    }

    /** 新规则的 15 注不动。后 5 注按近 30 期直选切换补法，直选没有更多就留这套新规则原来的补法。
     *  福彩3D 大趋势再把连续两期以上、又被近上期挤出热号格子的组选按定位分留回直选序，不换掉已经多出来的直选。 */
    private static int[] dynamicTickets(int[][] digits, int end, boolean pl3, TenRule rule) {
        int[] core = clipTo(tenTickets(digits, end, pl3, rule), TREND_OUT);
        int mode = dynamicExtraMode(digits, end, pl3, rule);
        int[] extra = extraFive(digits, end, pl3, rule, core, mode);
        if (!pl3 && rule != null && rule.kind == 2 && rule.window >= 100) {
            extra = keepStickyGroups(digits, end, pl3, rule, core, extra, 2);
        }
        return joinBets(core, extra);
    }

    private static int supplementMode(boolean pl3, TenRule rule) {
        if (rule != null && rule.window >= 100) {
            return pl3 ? 4 : 1;
        }
        return pl3 ? 5 : 9;
    }

    private static String supplementName(boolean pl3, TenRule rule) {
        return "固定补5 " + modeLabel(supplementMode(pl3, rule));
    }

    private static String modeLabel(int mode) {
        return switch (mode) {
            case 1 -> "第二序";
            case 4 -> "按分不贴";
            case 5 -> "冷号";
            case 9 -> "三位外扩";
            case 12 -> "和值";
            case 0 -> "原池后5";
            default -> "补法" + mode;
        };
    }

    private static int[] lastNeigh(int id) {
        int[] out = new int[16];
        boolean[] used = new boolean[1000];
        int f = addPlain(out, used, 0, id);
        f = addPerms(out, used, f, id);
        int h = id / 100;
        int t = (id / 10) % 10;
        int u = id % 10;
        for (int d : new int[]{-1, 1}) {
            f = addPlain(out, used, f, ((h + d + 10) % 10) * 100 + t * 10 + u);
            f = addPlain(out, used, f, h * 100 + ((t + d + 10) % 10) * 10 + u);
            f = addPlain(out, used, f, h * 100 + t * 10 + ((u + d + 10) % 10));
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] takeFill(int[] head, int[] tail, int keepHead) {
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        int n = Math.min(keepHead, head == null ? 0 : head.length);
        for (int i = 0; i < n && f < 20; i++) {
            f = addPlain(out, used, f, head[i]);
        }
        if (tail != null) {
            for (int i = 0; i < tail.length && f < 20; i++) {
                f = addPlain(out, used, f, tail[i]);
            }
        }
        if (head != null) {
            for (int i = n; i < head.length && f < 20; i++) {
                f = addPlain(out, used, f, head[i]);
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 15 注，数据窗口 30 期。近 30 期直选多的留下，直选相同再留直选+组选。再往前 100 期至少 1 个直选。 */
    private static TenRule highRule(boolean pl3) {
        if (pl3) {
            // 热冷各半 30 期 2x2x6，衰减 0.92，热近冷二序 8，个位 -1。近 200 期 9 直，再往前 200 期 3 直，高于 3x2x6 的 8 直和 3 直。
            TenRule rule = new TenRule(9, 30, 2, 2, 6, 2, -1);
            rule.decay = 0.92;
            rule.cut = 12;
            rule.keep = 8;
            return rule;
        }
        // 热冷各半 30 期 4x5x2，衰减 0.85，热近冷分 8，十位 -1。近 200 期 9 直，再往前 200 期 5 直，高于不衰减的 6 直和 1 直。
        TenRule rule = new TenRule(9, 30, 4, 5, 2, 1, -1);
        rule.decay = 0.85;
        rule.cut = 8;
        rule.keep = 8;
        return rule;
    }

    /** 短周期选规则用的期数。只看开奖前这 30 期，再预测下一期。 */
    private static final int SHORT_LOOK = 30;
    /** 这几期的直选、组选排在整窗前面。更早的期只用来拆平。 */
    private static final int SHORT_RECENT = 8;

    private static final class ShortPick {
        int n;
        int mark;
        TenRule rule;
        String note;
        int[] bets;
    }

    private static final class ShortCand {
        TenRule rule;
        int zx;
        int grp;
    }

    /** 某一套冷热窗口在近 30 期每个出票点上的定位分。 */
    private static final class HotPack {
        int len;
        int[] draw;
        int[] prev;
        double[][][] pos;
        int[][][] ord;
    }

    private static void rememberShort(boolean pl3, String note) {
        if (pl3) {
            plCoverNote = note;
        } else {
            sdCoverNote = note;
        }
    }

    private static int shortMark(int[][] digits, int end) {
        int mark = end;
        int from = Math.max(0, end - SHORT_LOOK);
        for (int t = from; t < end; t++) {
            mark = mark * 1009 + code(digits[t]);
        }
        return mark;
    }

    /**
     * 在最近 30 期上留下规则。最近 8 期直选多的优先，直选相同再留组选更多的。
     * 更早的期只在最近这 8 期打平时再比。候选都是近 10、20、30 期的冷热走势。
     * 现行规则一直留在比较里。
     */
    private static TenRule pickShort(int[][] digits, int end, boolean pl3) {
        long t0 = System.currentTimeMillis();
        String name = pl3 ? "排列三" : "福彩3D";
        int from = Math.max(40, end - SHORT_LOOK);
        TenRule current = highRule(pl3);
        if (from >= end) {
            return current;
        }
        HotPack cold = packHot(digits, from, end, 0, 1, true);
        Map<String, HotPack> hots = new HashMap<>();
        List<TenRule> bases = shortBases();
        List<TenRule> seeds = new ArrayList<>();
        seeds.add(current);
        TrendBoard board = new TrendBoard();
        int bi = 0;
        for (TenRule base : bases) {
            if ((bi++ % 600) == 0) {
                System.out.println(name + " 短周期快扫 " + bi + "/" + bases.size());
            }
            HotPack hot = cold;
            if (base.kind != 3) {
                String key = base.window + ":" + Math.round(base.decay * 100);
                hot = hots.get(key);
                if (hot == null) {
                    hot = packHot(digits, from, end, base.window, base.decay, false);
                    hots.put(key, hot);
                }
            }
            seeds.add(fastShort(hot, cold, base, board).rule);
        }
        List<Hit30> exact = new ArrayList<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (TenRule seed : seeds) {
            if (!seen.add(trendKey(seed))) {
                continue;
            }
            exact.add(scoreLookN(digits, from, end, pl3, seed, SANMA_OUT));
        }
        exact.sort(Flow1000Ranker::shortHitOrder);
        int bestTail = exact.isEmpty() ? 0 : exact.get(0).tail;
        int[] oldHit = countIssued(digits, from, end, pl3, current);
        TenRule chosen = current;
        int chosenZ = oldHit[0];
        int chosenG = oldHit[1];
        int chosenRz = oldHit[2];
        int chosenRg = oldHit[3];
        int checked = 0;
        for (Hit30 hit : exact) {
            if (checked >= 24) {
                break;
            }
            if (hit.tail < bestTail - 1 && checked >= 8) {
                break;
            }
            checked++;
            if (sameRule(hit.rule, current)) {
                continue;
            }
            int[] zg = countIssued(digits, from, end, pl3, hit.rule);
            if (zg[2] > chosenRz || (zg[2] == chosenRz && zg[3] > chosenRg)
                    || (zg[2] == chosenRz && zg[3] == chosenRg && zg[0] > chosenZ)
                    || (zg[2] == chosenRz && zg[3] == chosenRg && zg[0] == chosenZ && zg[1] > chosenG)) {
                chosen = hit.rule;
                chosenZ = zg[0];
                chosenG = zg[1];
                chosenRz = zg[2];
                chosenRg = zg[3];
            }
        }
        chosen.zx = chosenZ;
        chosen.grp = chosenG;
        System.out.println(name + " 短周期近" + (end - from) + " 现行近" + SHORT_RECENT + " "
                + oldHit[2] + "直" + oldHit[3] + "组、全窗 " + oldHit[0] + "直" + oldHit[1]
                + "组，留下近" + SHORT_RECENT + " " + chosenRz + "直" + chosenRg + "组、全窗 "
                + chosenZ + "直" + chosenG + "组 " + trendBody(chosen)
                + " 耗时" + (System.currentTimeMillis() - t0) + "ms");
        return chosen;
    }

    /** 最近 8 期直选、组选在前，全窗直选、组选只在最近打平时再比。 */
    private static int shortHitOrder(Hit30 a, Hit30 b) {
        if (a.tail != b.tail) {
            return Integer.compare(b.tail, a.tail);
        }
        if (a.tailGrp != b.tailGrp) {
            return Integer.compare(b.tailGrp, a.tailGrp);
        }
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        if (a.grp != b.grp) {
            return Integer.compare(b.grp, a.grp);
        }
        return Double.compare(a.overlap(), b.overlap());
    }

    private static boolean sameRule(TenRule a, TenRule b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return trendKey(a).equals(trendKey(b));
    }

    /** 返回全窗直选、全窗组选、最近 8 期直选、最近 8 期组选。组选含直选。 */
    private static int[] countIssued(int[][] digits, int from, int end, boolean pl3, TenRule rule) {
        int recentFrom = Math.max(from, end - SHORT_RECENT);
        int z = 0;
        int g = 0;
        int rz = 0;
        int rg = 0;
        for (int t = from; t < end; t++) {
            int[] bets = publishTickets(digits, t, pl3, rule);
            int id = code(digits[t]);
            boolean direct = has(bets, id);
            boolean group = groupHit(bets, id);
            if (direct) {
                z++;
            }
            if (group) {
                g++;
            }
            if (t >= recentFrom) {
                if (direct) {
                    rz++;
                }
                if (group) {
                    rg++;
                }
            }
        }
        return new int[]{z, g, rz, rg};
    }

    /** 热位、冷位、热冷各半。窗口只用近 10、20、30 期，越近的开奖权重越大。 */
    private static List<TenRule> shortBases() {
        List<TenRule> out = new ArrayList<>();
        int[] windows = {10, 20, 30};
        double[] decays = {1, 0.92, 0.85};
        for (int w : windows) {
            for (int a = 2; a <= 6; a++) {
                for (int b = 2; b <= 6; b++) {
                    for (int c = 2; c <= 6; c++) {
                        int prod = a * b * c;
                        if (prod < 12 || prod > 48) {
                            continue;
                        }
                        for (double decay : decays) {
                            addShort(out, 2, w, a, b, c, decay, 2, 0);
                            addShort(out, 3, w, a, b, c, decay, 2, 0);
                            addShort(out, 9, w, a, b, c, decay, 8, 8);
                            addShort(out, 9, w, a, b, c, decay, 12, 8);
                        }
                    }
                }
            }
        }
        return out;
    }

    private static void addShort(List<TenRule> out, int kind, int window, int a, int b, int c,
                                 double decay, int cut, int keep) {
        TenRule rule = new TenRule(kind, window, a, b, c);
        rule.decay = decay;
        rule.cut = cut;
        rule.keep = keep;
        out.add(rule);
    }

    private static HotPack packHot(int[][] digits, int from, int end, int window, double decay, boolean cold) {
        int len = Math.max(0, end - from);
        HotPack pack = new HotPack();
        pack.len = len;
        pack.draw = new int[len];
        pack.prev = new int[len];
        pack.pos = new double[len][][];
        pack.ord = new int[len][3][10];
        for (int i = 0; i < len; i++) {
            int t = from + i;
            pack.draw[i] = code(digits[t]);
            pack.prev[i] = t > 0 ? code(digits[t - 1]) : 0;
            pack.pos[i] = cold ? coldPos(digits, t) : hotPos(digits, t, window, decay);
            for (int p = 0; p < 3; p++) {
                orderDigits(pack.pos[i][p], pack.ord[i][p]);
            }
        }
        return pack;
    }

    private static double[][] hotPos(int[][] digits, int end, int window, double decay) {
        double[][] pos = new double[3][10];
        int from = Math.max(0, end - Math.max(1, window));
        int len = end - from;
        for (int i = 0; i < len; i++) {
            double wgt = decay >= 0.999 ? 1.0 : Math.pow(decay, len - 1 - i);
            int t = from + i;
            for (int p = 0; p < 3; p++) {
                pos[p][digits[t][p]] += wgt;
            }
        }
        return pos;
    }

    private static double[][] coldPos(int[][] digits, int end) {
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            for (int x = 0; x < 10; x++) {
                pos[p][x] = om[x];
            }
        }
        return pos;
    }

    /** 快扫只用来缩短名单。平移后最近 8 期直选更多的留下，再比组选，更早的期只拆平。 */
    private static ShortCand fastShort(HotPack hot, HotPack cold, TenRule rule, TrendBoard board) {
        int aN = Math.min(10, Math.max(1, rule.a));
        int bN = Math.min(10, Math.max(1, rule.b));
        int cN = Math.min(10, Math.max(1, rule.c));
        int len = hot.len;
        int[][] kept = new int[len][];
        for (int i = 0; i < len; i++) {
            int n;
            if (rule.kind == 9) {
                int hotCut = (rule.cut == 8 || rule.cut == 12) ? 2 : rule.cut;
                int coldCut = (rule.cut == 8 || rule.cut == 12) ? 1 : rule.cut;
                int keep = rule.keep > 0 ? rule.keep : 10;
                int hotN = fillBox(hot.ord[i], hot.pos[i], aN, bN, cN, hot.prev[i], hotCut, board.ids, board.scores);
                int coldN = fillBox(cold.ord[i], cold.pos[i], aN, bN, cN, hot.prev[i], coldCut, board.idsB, board.scoresB);
                n = merge15(board, board.ids, hotN, board.idsB, coldN, keep);
            } else {
                int got = fillBox(hot.ord[i], hot.pos[i], aN, bN, cN, hot.prev[i], rule.cut, board.ids, board.scores);
                n = Math.min(SANMA_OUT, got);
                System.arraycopy(board.ids, 0, board.merged, 0, n);
            }
            kept[i] = Arrays.copyOf(board.merged, n);
        }
        int bestRz = -1;
        int bestRg = -1;
        int bestOz = -1;
        int bestOg = -1;
        int bestPos = -1;
        int bestDelta = 0;
        int recentCut = Math.max(0, len - SHORT_RECENT);
        for (int pos = -1; pos <= 2; pos++) {
            int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
            for (int delta : deltas) {
                int dh = pos == 0 ? delta : 0;
                int dt = pos == 1 ? delta : 0;
                int du = pos == 2 ? delta : 0;
                int rz = 0;
                int rg = 0;
                int oz = 0;
                int og = 0;
                for (int i = 0; i < len; i++) {
                    int id = hot.draw[i];
                    int g = groupKey(id);
                    boolean direct = false;
                    boolean group = false;
                    int[] row = kept[i];
                    for (int k = 0; k < row.length; k++) {
                        int sid = pos < 0 ? row[k] : shiftId(row[k], dh, dt, du, true);
                        if (sid == id) {
                            direct = true;
                        }
                        if (groupKey(sid) == g) {
                            group = true;
                        }
                    }
                    if (i >= recentCut) {
                        if (direct) {
                            rz++;
                        }
                        if (group) {
                            rg++;
                        }
                    } else {
                        if (direct) {
                            oz++;
                        }
                        if (group) {
                            og++;
                        }
                    }
                }
                if (rz > bestRz || (rz == bestRz && rg > bestRg)
                        || (rz == bestRz && rg == bestRg && oz > bestOz)
                        || (rz == bestRz && rg == bestRg && oz == bestOz && og > bestOg)) {
                    bestRz = rz;
                    bestRg = rg;
                    bestOz = oz;
                    bestOg = og;
                    bestPos = pos;
                    bestDelta = pos < 0 ? 0 : delta;
                }
            }
        }
        ShortCand cand = new ShortCand();
        cand.rule = copyRule(rule, bestPos, bestDelta, 0);
        cand.zx = Math.max(0, bestRz + Math.max(0, bestOz));
        cand.grp = Math.max(0, bestRg + Math.max(0, bestOg));
        return cand;
    }

    private static final int TEN_LOOK = 10;

    private static final class TenRule {
        final int kind;
        final int window;
        final int a;
        final int b;
        final int c;
        final int pos;
        final int delta;
        /** 小于 1 时，窗口里越近的期权重越大，热号不会整窗黏住。 */
        double decay = 1;
        /** 从 20 注末尾换上期邻域的注数。0 表示不换。 */
        int fresh;
        /** 0 嵌套截取，1 格子分最高，2 离上期最近，4 高分并留同组第二序，5 近号加跳号，6 跳号优先，8 热号贴近、冷号按分，12 冷号再留第二序。 */
        int cut;
        /** cut=5 时近号保留的注数，其余留给离上期至少差两位的号。 */
        int keep;
        int zx;
        int grp;

        TenRule(int kind, int window, int a, int b, int c) {
            this(kind, window, a, b, c, -1, 0);
        }

        TenRule(int kind, int window, int a, int b, int c, int pos, int delta) {
            this.kind = kind;
            this.window = window;
            this.a = a;
            this.b = b;
            this.c = c;
            this.pos = pos;
            this.delta = delta;
        }

        String text() {
            String body = switch (kind) {
                case 0 -> "近号原号" + window;
                case 1 -> "近号全序" + window;
                case 2 -> "热位" + window + " " + a + "x" + b + "x" + c;
                case 3 -> "冷位" + window + " " + a + "x" + b + "x" + c;
                case 4 -> "跟号" + window + " " + a + "x" + b + "x" + c;
                case 5 -> "近热6码" + window;
                case 9 -> "热冷各半" + window + " " + a + "x" + b + "x" + c;
                default -> "定位底不平移";
            };
            if (decay < 0.999) {
                body += String.format(Locale.ROOT, " 衰减%.2f", decay);
            }
            if (cut == 1) {
                body += " 高分";
            } else if (cut == 2) {
                body += " 近上期";
            } else if (cut == 4) {
                body += " 二序";
            } else if (cut == 5) {
                body += " 近" + keep + "跳";
            } else if (cut == 6) {
                body += " 跳号优先";
            } else if (cut == 8) {
                body += " 热近冷分" + (keep > 0 ? keep : 10);
            } else if (cut == 12) {
                body += " 热近冷二序" + (keep > 0 ? keep : 10);
            }
            if (pos >= 0) {
                body += (pos == 0 ? " 百" : pos == 1 ? " 十" : " 个") + (delta > 0 ? "+1" : "-1");
            }
            if (fresh > 0) {
                body += " 尾" + fresh + "上期邻域";
            }
            return "近" + SANMA_LOOK + "走期 " + zx + "直" + grp + "组 " + body;
        }
    }

    private static TenRule pickTenRule(int[][] digits, int end, boolean pl3) {
        int from = Math.max(40, end - TEN_LOOK);
        TenRule best = highRule(pl3);
        scoreWindow(digits, from, end, pl3, best);
        for (TenRule rule : tenCandidates()) {
            int[][] cache = new int[end][];
            int z = 0;
            int g = 0;
            for (int t = from; t < end; t++) {
                cache[t] = tenBase(digits, t, pl3, rule);
                int id = code(digits[t]);
                if (has(cache[t], id)) {
                    z++;
                }
                if (groupHit(cache[t], id)) {
                    g++;
                }
            }
            rule.zx = z;
            rule.grp = g;
            if (z > best.zx) {
                best = rule;
            }
            for (int pos = 0; pos < 3; pos++) {
                for (int d : new int[]{-1, 1}) {
                    int nz = 0;
                    int ng = 0;
                    int[] off = {0, 0, 0};
                    off[pos] = d;
                    for (int t = from; t < end; t++) {
                        int[] bets = applyShift(cache[t], off[0], off[1], off[2], true, false);
                        int id = code(digits[t]);
                        if (has(bets, id)) {
                            nz++;
                        }
                        if (groupHit(bets, id)) {
                            ng++;
                        }
                    }
                    if (nz > best.zx) {
                        best = new TenRule(rule.kind, rule.window, rule.a, rule.b, rule.c, pos, d);
                        best.zx = nz;
                        best.grp = ng;
                    }
                }
            }
        }
        return best;
    }

    private static void scoreWindow(int[][] digits, int from, int end, boolean pl3, TenRule rule) {
        int z = 0;
        int g = 0;
        for (int t = from; t < end; t++) {
            int[] bets = tenTickets(digits, t, pl3, rule);
            int id = code(digits[t]);
            if (has(bets, id)) {
                z++;
            }
            if (groupHit(bets, id)) {
                g++;
            }
        }
        rule.zx = z;
        rule.grp = g;
    }

    /** 只给发出去的前 keep 注打分，说明和票面注数一致。 */
    private static void scoreKept(int[][] digits, int from, int end, boolean pl3, TenRule rule, int keep) {
        int z = 0;
        int g = 0;
        for (int t = from; t < end; t++) {
            int[] bets = clipTo(tenTickets(digits, t, pl3, rule), keep);
            int id = code(digits[t]);
            if (has(bets, id)) {
                z++;
            }
            if (groupHit(bets, id)) {
                g++;
            }
        }
        rule.zx = z;
        rule.grp = g;
    }

    private static List<TenRule> tenCandidates() {
        List<TenRule> out = new ArrayList<>();
        for (int k = 1; k <= 20; k++) {
            out.add(new TenRule(0, k, 0, 0, 0));
            out.add(new TenRule(1, k, 0, 0, 0));
        }
        int[] windows = {5, 8, 10, 12, 15};
        for (int w : windows) {
            out.add(new TenRule(5, w, 0, 0, 0));
            for (int a = 1; a <= 8; a++) {
                for (int b = 1; b <= 8; b++) {
                    for (int c = 1; c <= 8; c++) {
                        int prod = a * b * c;
                        if (prod < 10 || prod > 24) {
                            continue;
                        }
                        out.add(new TenRule(2, w, a, b, c));
                        out.add(new TenRule(3, w, a, b, c));
                        out.add(new TenRule(4, w, a, b, c));
                    }
                }
            }
            int[][] wide = {{10, 2, 1}, {10, 1, 2}, {2, 10, 1}, {1, 10, 2}, {2, 1, 10}, {1, 2, 10}};
            for (int[] sh : wide) {
                out.add(new TenRule(2, w, sh[0], sh[1], sh[2]));
                out.add(new TenRule(3, w, sh[0], sh[1], sh[2]));
                out.add(new TenRule(4, w, sh[0], sh[1], sh[2]));
            }
        }
        out.add(new TenRule(6, 0, 0, 0, 0));
        return out;
    }

    private static int[] tenTickets(int[][] digits, int end, boolean pl3, TenRule rule) {
        Map<String, int[][]> cache = SHORT_TICKETS.get();
        String key = null;
        int[][] row = null;
        if (cache != null && end >= 0) {
            key = trendKey(rule);
            row = cache.get(key);
            if (row != null && end < row.length && row[end] != null) {
                return row[end];
            }
        }
        int[] tickets = compose(digits, end, tenBase(digits, end, pl3, rule), rule);
        if (cache != null && end >= 0) {
            if (row == null) {
                row = new int[digits.length + 1][];
                cache.put(key, row);
            }
            if (end < row.length) {
                row[end] = tickets;
            }
        }
        return tickets;
    }

    private static int[] tenBase(int[][] digits, int end, boolean pl3, TenRule rule) {
        return switch (rule.kind) {
            case 0 -> recentCodes(digits, end, rule.window, false);
            case 1 -> recentCodes(digits, end, rule.window, true);
            case 2, 3, 4 -> tenBox(digits, end, rule);
            case 5 -> sixPool20(digits, end, rule.window, rule.decay);
            case 9 -> mixHotCold(digits, end, rule);
            default -> base20(digits, end, pl3);
        };
    }

    private static int[] tenBox(int[][] digits, int end, TenRule rule) {
        int[] take = {Math.min(10, rule.a), Math.min(10, rule.b), Math.min(10, rule.c)};
        double[][] pos = boxPos(digits, end, rule);
        if (rule.cut == 4) {
            return scoreAndSecond(pos, take);
        }
        if (rule.cut <= 0) {
            return boxCross(pos, take);
        }
        int last = end > 0 ? code(digits[end - 1]) : 0;
        if (rule.cut == 5) {
            return nearAndJump(pos, take, last, rule.keep > 0 ? rule.keep : 10);
        }
        if (rule.cut == 6) {
            return farFirst(pos, take, last);
        }
        return boxPick(pos, take, last, rule.cut);
    }

    /** 一部分留离上期最近的号，其余留给至少差两位、定位分更高的号。 */
    private static int[] nearAndJump(double[][] pos, int[] take, int last, int keepNear) {
        int[] near = boxPick(pos, take, last, 2);
        int[] ranked = boxPick(pos, take, last, 1);
        int[] jump = new int[ranked.length];
        int[] close = new int[ranked.length];
        int jf = 0;
        int cf = 0;
        for (int id : ranked) {
            if (posHamming(id, last) >= 2) {
                jump[jf++] = id;
            } else {
                close[cf++] = id;
            }
        }
        int[] tail = new int[jf + cf];
        System.arraycopy(jump, 0, tail, 0, jf);
        System.arraycopy(close, 0, tail, jf, cf);
        return takeFill(near, tail, Math.max(0, Math.min(20, keepNear)));
    }

    private static int posHamming(int a, int b) {
        int h = 0;
        if (a / 100 != b / 100) {
            h++;
        }
        if ((a / 10) % 10 != (b / 10) % 10) {
            h++;
        }
        if (a % 10 != b % 10) {
            h++;
        }
        return h;
    }

    /**
     * 热位和遗漏冷位各留一部分。cut=8/12 时热号仍贴上期，冷号按遗漏分取，不再跟着上期走。
     * keep 是热号注数，其余给冷号。
     */
    private static int[] mixHotCold(int[][] digits, int end, TenRule rule) {
        TenRule hot = new TenRule(2, rule.window, rule.a, rule.b, rule.c);
        hot.decay = rule.decay;
        TenRule cold = new TenRule(3, rule.window, rule.a, rule.b, rule.c);
        int keepHot = rule.keep > 0 ? rule.keep : 10;
        if (rule.cut == 8 || rule.cut == 12) {
            hot.cut = 2;
            cold.cut = 1;
        } else {
            hot.cut = rule.cut;
            cold.cut = rule.cut;
        }
        int[] take = {Math.min(10, rule.a), Math.min(10, rule.b), Math.min(10, rule.c)};
        int[] coldBets = rule.cut == 12
                ? scoreAndSecond(boxPos(digits, end, cold), take)
                : tenBox(digits, end, cold);
        return takeFill(tenBox(digits, end, hot), coldBets, keepHot);
    }

    /** 格子里先留离上期至少差两位的号，按定位分从高到低，剩下再补近号。 */
    private static int[] farFirst(double[][] pos, int[] take, int last) {
        int[] a = topK(pos[0], Math.max(1, take[0]));
        int[] b = topK(pos[1], Math.max(1, take[1]));
        int[] c = topK(pos[2], Math.max(1, take[2]));
        int nAll = a.length * b.length * c.length;
        int[] all = new int[nAll];
        double[] score = new double[nAll];
        int n = 0;
        for (int x : a) {
            for (int y : b) {
                for (int z : c) {
                    int id = x * 100 + y * 10 + z;
                    all[n] = id;
                    double far = posHamming(id, last) >= 2 ? 1000 : 0;
                    score[n] = far + pos[0][x] + pos[1][y] + pos[2][z];
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int cmp = Double.compare(score[j], score[i]);
            return cmp != 0 ? cmp : Integer.compare(all[i], all[j]);
        });
        int[] out = new int[Math.min(20, n)];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < n && f < 20; i++) {
            f = addPlain(out, used, f, all[ord[i]]);
        }
        return Arrays.copyOf(out, f);
    }

    /** 格子按定位分从高到低取，每个组选最多留两个顺序，用来补组选。 */
    private static int[] scoreAndSecond(double[][] pos, int[] take) {
        int[] a = topK(pos[0], Math.max(1, take[0]));
        int[] b = topK(pos[1], Math.max(1, take[1]));
        int[] c = topK(pos[2], Math.max(1, take[2]));
        int nAll = a.length * b.length * c.length;
        int[] all = new int[nAll];
        double[] score = new double[nAll];
        int n = 0;
        for (int x : a) {
            for (int y : b) {
                for (int z : c) {
                    int id = x * 100 + y * 10 + z;
                    all[n] = id;
                    score[n] = pos[0][x] + pos[1][y] + pos[2][z];
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int cmp = Double.compare(score[j], score[i]);
            return cmp != 0 ? cmp : Integer.compare(all[i], all[j]);
        });
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        boolean[] grouped = new boolean[1000];
        int f = 0;
        for (int i = 0; i < n && f < 20; i++) {
            int id = all[ord[i]];
            int g = groupKey(id);
            if (grouped[g]) {
                continue;
            }
            f = addPlain(out, used, f, id);
            grouped[g] = true;
            int second = secondOrder(id, pos);
            if (second >= 0 && f < 20) {
                f = addPlain(out, used, f, second);
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int secondOrder(int id, double[][] pos) {
        int best = -1;
        double bestS = -1e18;
        for (int perm : allPerms(id)) {
            if (perm == id) {
                continue;
            }
            double s = seqScore(perm, pos);
            if (s > bestS) {
                bestS = s;
                best = perm;
            }
        }
        return best;
    }

    /** 最近开出的原号，不够 20 再按新到旧补全序。不做加减。 */
    private static int[] recentCodes(int[][] digits, int end, int take, boolean permsFirst) {
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        int from = Math.max(0, end - Math.max(1, take));
        if (permsFirst) {
            for (int t = end - 1; t >= from && f < 20; t--) {
                f = addPerms(out, used, f, code(digits[t]));
            }
        } else {
            for (int t = end - 1; t >= from && f < 20; t--) {
                f = addPlain(out, used, f, code(digits[t]));
            }
            for (int t = end - 1; t >= 0 && f < 20; t--) {
                f = addPerms(out, used, f, code(digits[t]));
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int addPerms(int[] out, boolean[] used, int f, int id) {
        for (int perm : allPerms(id)) {
            f = addPlain(out, used, f, perm);
            if (f >= 20) {
                break;
            }
        }
        return f;
    }

    private static int[] rankBox20(int[][] digits, int end, int w, int[] take, boolean cold, double decay) {
        double[][] pos = new double[3][10];
        if (cold) {
            for (int p = 0; p < 3; p++) {
                int[] om = omission(digits, end, p);
                for (int x = 0; x < 10; x++) {
                    pos[p][x] = om[x];
                }
            }
        } else {
            int from = Math.max(0, end - w);
            int len = end - from;
            for (int i = 0; i < len; i++) {
                double wgt = decay >= 0.999 ? 1.0 : Math.pow(decay, len - 1 - i);
                int t = from + i;
                for (int p = 0; p < 3; p++) {
                    pos[p][digits[t][p]] += wgt;
                }
            }
        }
        return boxCross(pos, take);
    }

    /** 上一期该位开了什么，这段里它后面最常跟什么。 */
    private static int[] transBox20(int[][] digits, int end, int w, int[] take, double decay) {
        if (end < 2) {
            return new int[0];
        }
        double[][][] trans = new double[3][10][10];
        int from = Math.max(1, end - w);
        int len = end - from;
        for (int i = 0; i < len; i++) {
            double wgt = decay >= 0.999 ? 1.0 : Math.pow(decay, len - 1 - i);
            int t = from + i;
            for (int p = 0; p < 3; p++) {
                trans[p][digits[t - 1][p]][digits[t][p]] += wgt;
            }
        }
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int prev = digits[end - 1][p];
            for (int x = 0; x < 10; x++) {
                pos[p][x] = trans[p][prev][x];
            }
        }
        return boxCross(pos, take);
    }

    private static int[] boxCross(double[][] pos, int[] take) {
        int[] a = topK(pos[0], take[0]);
        int[] b = topK(pos[1], take[1]);
        int[] c = topK(pos[2], take[2]);
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int x : a) {
            for (int y : b) {
                for (int z : c) {
                    f = addPlain(out, used, f, x * 100 + y * 10 + z);
                    if (f >= 20) {
                        return Arrays.copyOf(out, f);
                    }
                }
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 近窗出现最多的 6 个数字，组成 20 个组六，每组只留定位分最高的一个顺序。 */
    private static int[] sixPool20(int[][] digits, int end, int w, double decay) {
        double[] heat = new double[10];
        double[][] pos = new double[3][10];
        int from = Math.max(0, end - w);
        int len = end - from;
        for (int i = 0; i < len; i++) {
            double wgt = decay >= 0.999 ? 1.0 : Math.pow(decay, len - 1 - i);
            int t = from + i;
            for (int p = 0; p < 3; p++) {
                heat[digits[t][p]] += wgt;
                pos[p][digits[t][p]] += wgt;
            }
        }
        int ban = end > 0 ? code(digits[end - 1]) : -1;
        int[] six = topK(heat, 6);
        return zu6Of(six, pos, ban);
    }

    private static int[] rawTickets(int[][] digits, int end, boolean pl3, NearPick pick) {
        int[] base = baseByMode(digits, end, pick.mode);
        int[] off = fitShift(digits, end, pl3, pick.window, 1, true, pick.decay, pick.recentTie);
        return applyShift(base, off[0], off[1], off[2], true, false);
    }

    private static final class DailyFix {
        final boolean extraOrder;
        final int dh;
        final int dt;
        final int du;
        final String text;

        DailyFix(boolean extraOrder, int dh, int dt, int du, String text) {
            this.extraOrder = extraOrder;
            this.dh = dh;
            this.dt = dt;
            this.du = du;
            this.text = text;
        }

        static DailyFix none() {
            return new DailyFix(false, 0, 0, 0, "上期命中，不纠偏");
        }
    }

    /** 把上一期预测相对开奖的偏差，加到本期已经生成的 20 注上。 */
    private static int[] applyLastBias(int[] now, DailyFix fix) {
        if (fix == null || now == null || now.length == 0) {
            return now;
        }
        if (!fix.extraOrder && fix.dh == 0 && fix.dt == 0 && fix.du == 0) {
            return now;
        }
        return shapeTickets(now, new int[]{fix.dh, fix.dt, fix.du}, fix.extraOrder, -1);
    }

    /** 上一期预测对开奖的偏差：同号不同序，或某个位置差 1。 */
    private static DailyFix classifyMiss(int[] bets, int draw) {
        if (has(bets, draw)) {
            return DailyFix.none();
        }
        if (groupHit(bets, draw)) {
            return new DailyFix(true, 0, 0, 0, "上期同号不同序，补第二序");
        }
        int bestPerm = -1;
        int bestSrc = -1;
        int bestAbs = 99;
        int bestNz = 9;
        int[] bestW = {0, 0, 0};
        for (int bet : bets) {
            for (int perm : allPerms(bet)) {
                int[] w = wrapDiff(perm, draw);
                int abs = Math.abs(w[0]) + Math.abs(w[1]) + Math.abs(w[2]);
                int nz = 0;
                for (int p = 0; p < 3; p++) {
                    if (w[p] != 0) {
                        nz++;
                    }
                }
                if (abs < bestAbs || (abs == bestAbs && nz < bestNz)) {
                    bestAbs = abs;
                    bestNz = nz;
                    bestW = w;
                    bestPerm = perm;
                    bestSrc = bet;
                }
            }
        }
        boolean extra = bestPerm != bestSrc;
        int dh = clamp1(bestW[0]);
        int dt = clamp1(bestW[1]);
        int du = clamp1(bestW[2]);
        if (bestNz == 1 && bestAbs == 1) {
            String pos = dh != 0 ? "百" : dt != 0 ? "十" : "个";
            int d = dh + dt + du;
            String kind = extra ? "上期组选差1，补序并" : "上期直选差1，";
            return new DailyFix(extra, dh, dt, du, kind + pos + (d > 0 ? "+1" : "-1"));
        }
        StringBuilder sb = new StringBuilder("上期较远，按近号每位最多移1");
        sb.append(axisText("百", dh)).append(axisText("十", dt)).append(axisText("个", du));
        if (extra) {
            sb.append("，并补第二序");
        }
        return new DailyFix(extra, dh, dt, du, sb.toString());
    }

    private static String axisText(String name, int d) {
        if (d == 0) {
            return "";
        }
        return " " + name + (d > 0 ? "+1" : "-1");
    }

    private static int clamp1(int d) {
        if (d > 0) {
            return 1;
        }
        if (d < 0) {
            return -1;
        }
        return 0;
    }

    private static int[] wrapDiff(int bet, int id) {
        int[] raw = posDiff(bet, id);
        return new int[]{wrapSigned(raw[0]), wrapSigned(raw[1]), wrapSigned(raw[2])};
    }

    private static int wrapSigned(int d) {
        d = Math.floorMod(d, 10);
        if (d > 5) {
            d -= 10;
        }
        return d;
    }

    private static int[] allPerms(int id) {
        int a = id / 100;
        int b = (id / 10) % 10;
        int c = id % 10;
        int[] d = {a, b, c};
        int[] out = new int[6];
        int n = 0;
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                if (j == i) {
                    continue;
                }
                int k = 3 - i - j;
                int perm = d[i] * 100 + d[j] * 10 + d[k];
                boolean seen = false;
                for (int u = 0; u < n; u++) {
                    if (out[u] == perm) {
                        seen = true;
                        break;
                    }
                }
                if (!seen) {
                    out[n++] = perm;
                }
            }
        }
        return Arrays.copyOf(out, n);
    }

    private static final class NearPick {
        final DigitMode mode;
        final int window;
        final double decay;
        final boolean recentTie;
        final boolean extraOrder;
        final int nudgePos;
        int[] liveOff;
        int[] liveBase;

        NearPick(DigitMode mode, int window, double decay, boolean recentTie, boolean extraOrder, int nudgePos) {
            this.mode = mode;
            this.window = window;
            this.decay = decay;
            this.recentTie = recentTie;
            this.extraOrder = extraOrder;
            this.nudgePos = nudgePos;
        }

        int cost() {
            return (extraOrder ? 4 : 0) + (nudgePos >= 0 ? 2 : 0);
        }

        String text() {
            String nudge = nudgePos < 0 ? "不补邻号" : (nudgePos == 0 ? "百" : nudgePos == 1 ? "十" : "个") + "位±1";
            String order = extraOrder ? "前4组再留1序" : "一组一序";
            return String.format(Locale.ROOT, "%s 窗%d 衰减%.2f%s %s %s",
                    mode, window, decay, recentTie ? " 近端平局" : "", order, nudge);
        }
    }

    private static NearPick defaultPick(boolean pl3) {
        if (pl3) {
            return new NearPick(DigitMode.HOT30, 13, 0.60, true, false, -1);
        }
        return new NearPick(DigitMode.BELL12, 16, 1.0, false, false, -1);
    }

    private static NearPick pickNear(int[][] digits, int end, boolean pl3) {
        NearPick base = defaultPick(pl3);
        int look = 30;
        int low = Math.max(40, end - look - base.window);
        int from = Math.max(low + base.window, end - look);
        if (from >= end) {
            return base;
        }
        int[][] bets = new int[end + 1][];
        int[] draw = new int[end];
        int[] gk = new int[end];
        for (int t = low; t < end; t++) {
            draw[t] = code(digits[t]);
            gk[t] = groupKey(draw[t]);
            bets[t] = baseByMode(digits, t, base.mode);
        }
        bets[end] = baseByMode(digits, end, base.mode);
        int[][] offs = new int[end][];
        for (int s = from; s < end; s++) {
            offs[s] = offOnCache(bets, draw, gk, s, base.window, base.decay, base.recentTie);
        }
        int[] liveOff = offOnCache(bets, draw, gk, end, base.window, base.decay, base.recentTie);
        NearPick best = base;
        int bestZ = -1;
        int bestG = -1;
        int bestLastZ = -1;
        int bestLastG = -1;
        int bestCost = Integer.MAX_VALUE;
        for (boolean extra : new boolean[]{false, true}) {
            for (int nudge = -1; nudge <= 2; nudge++) {
                NearPick pick = new NearPick(base.mode, base.window, base.decay, base.recentTie, extra, nudge);
                int z = 0;
                int g = 0;
                int lastZ = -1;
                int lastG = -1;
                int i = 0;
                for (int s = from; s < end; s++, i++) {
                    int[] tickets = shapeTickets(bets[s], offs[s], extra, nudge);
                    int w = i + 1;
                    if (has(tickets, draw[s])) {
                        z += w;
                        lastZ = i;
                    }
                    if (groupHit(tickets, draw[s])) {
                        g += w;
                        lastG = i;
                    }
                }
                if (betterCover(z, g, lastZ, lastG, pick.cost(),
                        bestZ, bestG, bestLastZ, bestLastG, bestCost)) {
                    bestZ = z;
                    bestG = g;
                    bestLastZ = lastZ;
                    bestLastG = lastG;
                    bestCost = pick.cost();
                    best = pick;
                    best.liveOff = liveOff;
                    best.liveBase = bets[end];
                }
            }
        }
        return best;
    }

    private static int[] realize(int[][] digits, int end, NearPick pick) {
        if (pick.liveBase != null && pick.liveOff != null) {
            return shapeTickets(pick.liveBase, pick.liveOff, pick.extraOrder, pick.nudgePos);
        }
        int low = Math.max(40, end - 30 - pick.window);
        int[][] bets = new int[end + 1][];
        int[] draw = new int[end];
        int[] gk = new int[end];
        for (int t = low; t < end; t++) {
            draw[t] = code(digits[t]);
            gk[t] = groupKey(draw[t]);
            bets[t] = baseByMode(digits, t, pick.mode);
        }
        int[] off = offOnCache(bets, draw, gk, end, pick.window, pick.decay, pick.recentTie);
        return shapeTickets(baseByMode(digits, end, pick.mode), off, pick.extraOrder, pick.nudgePos);
    }

    private static int[] offOnCache(int[][] bets, int[] draw, int[] gk, int end, int window,
                                    double decay, boolean recentTie) {
        int from = Math.max(0, end - window);
        int bestZ = -1;
        int bestG = -1;
        int bestL1 = 99;
        int bestLastZ = -1;
        int bestLastG = -1;
        int bh = 0;
        int bt = 0;
        int bu = 0;
        for (int dh = -1; dh <= 1; dh++) {
            for (int dt = -1; dt <= 1; dt++) {
                for (int du = -1; du <= 1; du++) {
                    int z = 0;
                    int g = 0;
                    int lastZ = -1;
                    int lastG = -1;
                    for (int s = from; s < end; s++) {
                        int[] row = bets[s];
                        if (row == null) {
                            continue;
                        }
                        boolean hz = false;
                        boolean hg = false;
                        for (int bet : row) {
                            int sid = shiftId(bet, dh, dt, du, true);
                            if (sid == draw[s]) {
                                hz = true;
                            }
                            if (sid >= 0 && groupKey(sid) == gk[s]) {
                                hg = true;
                            }
                        }
                        int w = periodWeight(end - 1 - s, decay);
                        if (hz) {
                            z += w;
                            lastZ = s;
                        }
                        if (hg) {
                            g += w;
                            lastG = s;
                        }
                    }
                    int l1 = Math.abs(dh) + Math.abs(dt) + Math.abs(du);
                    if (betterShift(z, g, lastZ, lastG, l1, bestZ, bestG, bestLastZ, bestLastG, bestL1, recentTie)) {
                        bestZ = z;
                        bestG = g;
                        bestL1 = l1;
                        bestLastZ = lastZ;
                        bestLastG = lastG;
                        bh = dh;
                        bt = dt;
                        bu = du;
                    }
                }
            }
        }
        return new int[]{bh, bt, bu};
    }

    private static int[] shapeTickets(int[] base, int[] off, boolean extra, int nudgePos) {
        if (base == null || off == null) {
            return new int[0];
        }
        if (!extra && nudgePos < 0) {
            return applyShift(base, off[0], off[1], off[2], true, false);
        }
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        int reserve = (extra ? 4 : 0) + (nudgePos >= 0 ? 2 : 0);
        int keep = 20 - reserve;
        for (int i = 0; i < base.length && f < keep; i++) {
            f = addPlain(out, used, f, shiftId(base[i], off[0], off[1], off[2], true));
        }
        if (extra) {
            int n = Math.min(4, base.length);
            for (int i = 0; i < n && f < 20; i++) {
                int alt = altOrder(base[i]);
                if (alt >= 0) {
                    f = addPlain(out, used, f, shiftId(alt, off[0], off[1], off[2], true));
                }
            }
        }
        if (nudgePos >= 0 && base.length > 0 && f < 20) {
            int id = shiftId(base[0], off[0], off[1], off[2], true);
            f = addPlain(out, used, f, shiftOne(id, nudgePos, 1, true));
            if (f < 20) {
                f = addPlain(out, used, f, shiftOne(id, nudgePos, -1, true));
            }
        }
        for (int i = 0; i < base.length && f < 20; i++) {
            f = addPlain(out, used, f, shiftId(base[i], off[0], off[1], off[2], true));
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] baseByMode(int[][] digits, int end, DigitMode mode) {
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            pos[p] = modeScore(mode, digits, end, p);
        }
        int ban = end > 0 ? code(digits[end - 1]) : -1;
        return groups20(pos, ban, 3);
    }

    private static int shiftOne(int id, int pos, int delta, boolean wrap) {
        if (id < 0) {
            return -1;
        }
        int dh = pos == 0 ? delta : 0;
        int dt = pos == 1 ? delta : 0;
        int du = pos == 2 ? delta : 0;
        return shiftId(id, dh, dt, du, wrap);
    }

    private static int altOrder(int id) {
        int a = id / 100;
        int b = (id / 10) % 10;
        int c = id % 10;
        int[] cand = {
                a * 100 + c * 10 + b,
                b * 100 + a * 10 + c,
                b * 100 + c * 10 + a,
                c * 100 + a * 10 + b,
                c * 100 + b * 10 + a
        };
        for (int x : cand) {
            if (x != id) {
                return x;
            }
        }
        return -1;
    }

    private static int addPlain(int[] out, boolean[] used, int f, int id) {
        if (f >= out.length || id < 0 || used[id]) {
            return f;
        }
        used[id] = true;
        out[f] = id;
        return f + 1;
    }

    private static boolean betterCover(int z, int g, int lastZ, int lastG, int extra,
                                       int bestZ, int bestG, int bestLastZ, int bestLastG, int bestExtra) {
        if (z != bestZ) {
            return z > bestZ;
        }
        if (g != bestG) {
            return g > bestG;
        }
        if (lastZ != bestLastZ) {
            return lastZ > bestLastZ;
        }
        if (lastG != bestLastG) {
            return lastG > bestLastG;
        }
        return extra < bestExtra;
    }

    private static double[][] basePos(int[][] digits, int end, boolean pl3) {
        double[][] pos = new double[3][10];
        DigitMode mode = pl3 ? DigitMode.HOT30 : DigitMode.BELL12;
        for (int p = 0; p < 3; p++) {
            pos[p] = modeScore(mode, digits, end, p);
        }
        return pos;
    }

    /** 热组多留 depth 个顺序，其余组留 1 个，总数不超过 20。multi 是享受多顺序的组数。 */
    private static int[] mixedSix(double[][] pos, int ban, int multi, int depth) {
        double[] heat = new double[10];
        for (int p = 0; p < 3; p++) {
            for (int x = 0; x < 10; x++) {
                heat[x] += pos[p][x];
            }
        }
        int[] six = topK(heat, 6);
        int[][] ids = new int[20][6];
        double[][] sc = new double[20][6];
        int[] pc = new int[20];
        double[] best = new double[20];
        int g = 0;
        for (int i = 0; i < six.length; i++) {
            for (int j = i + 1; j < six.length; j++) {
                for (int k = j + 1; k < six.length; k++) {
                    int[] d = {six[i], six[j], six[k]};
                    int n = 0;
                    for (int a = 0; a < 3; a++) {
                        for (int b = 0; b < 3; b++) {
                            if (b == a) {
                                continue;
                            }
                            int c = 3 - a - b;
                            int id = d[a] * 100 + d[b] * 10 + d[c];
                            boolean seen = false;
                            for (int u = 0; u < n; u++) {
                                if (ids[g][u] == id) {
                                    seen = true;
                                    break;
                                }
                            }
                            if (seen || id == ban) {
                                continue;
                            }
                            ids[g][n] = id;
                            sc[g][n] = seqScore(id, pos);
                            n++;
                        }
                    }
                    for (int a = 1; a < n; a++) {
                        int id = ids[g][a];
                        double s = sc[g][a];
                        int b = a;
                        while (b > 0 && sc[g][b - 1] < s) {
                            ids[g][b] = ids[g][b - 1];
                            sc[g][b] = sc[g][b - 1];
                            b--;
                        }
                        ids[g][b] = id;
                        sc[g][b] = s;
                    }
                    pc[g] = n;
                    best[g] = n > 0 ? sc[g][0] : -1e18;
                    g++;
                }
            }
        }
        Integer[] order = new Integer[g];
        for (int i = 0; i < g; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> {
            int cmp = Double.compare(best[b], best[a]);
            return cmp != 0 ? cmp : Integer.compare(ids[a][0], ids[b][0]);
        });
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int rank = 0; rank < g && f < 20; rank++) {
            int gi = order[rank];
            int take = rank < multi ? depth : 1;
            if (take > pc[gi]) {
                take = pc[gi];
            }
            for (int u = 0; u < take && f < 20; u++) {
                int id = ids[gi][u];
                if (used[id]) {
                    continue;
                }
                used[id] = true;
                out[f++] = id;
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static void mixScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int cacheFrom = Math.max(50, n - 230);
        int r = 1;
        int dim = 3;
        int mixes = 6;
        int[] multi = {0, 3, 5, 8, 4, 6};
        int[] depth = {2, 2, 2, 2, 3, 3};
        boolean[][][][][] zx = new boolean[mixes][n][dim][dim][dim];
        boolean[][][][][] grp = new boolean[mixes][n][dim][dim][dim];
        for (int t = cacheFrom; t < n; t++) {
            double[][] pos = basePos(digits, t, pl3);
            int ban = code(digits[t - 1]);
            int id = code(digits[t]);
            int gk = groupKey(id);
            for (int k = 0; k < mixes; k++) {
                int[] bets = mixedSix(pos, ban, multi[k], depth[k]);
                for (int bet : bets) {
                    for (int dh = -r; dh <= r; dh++) {
                        for (int dt = -r; dt <= r; dt++) {
                            for (int du = -r; du <= r; du++) {
                                int sid = shiftId(bet, dh, dt, du, true);
                                if (sid == id) {
                                    zx[k][t][dh + r][dt + r][du + r] = true;
                                }
                                if (groupKey(sid) == gk) {
                                    grp[k][t][dh + r][dt + r][du + r] = true;
                                }
                            }
                        }
                    }
                }
            }
        }
        int window = pl3 ? plWindow : sdWindow;
        double decay = pl3 ? plDecay : sdDecay;
        boolean recentTie = pl3 ? plRecentTie : sdRecentTie;
        sb.append("===== ").append(name).append(" =====\n");
        for (int k = 0; k < mixes; k++) {
            int[] hit = countMix(zx[k], grp[k], n, window, decay, recentTie);
            sb.append(String.format(Locale.ROOT, "热组%d留%d序  近100 %d直%d组 | 前100 %d直%d组%n",
                    multi[k], depth[k], hit[0], hit[1], hit[2], hit[3]));
        }
        int[] adapt = new int[4];
        for (int t = n - 200; t < n; t++) {
            int bucket = t >= n - 100 ? 0 : 2;
            int bestZ = -1;
            int bestG = -1;
            int bestK = 0;
            for (int k = 0; k < mixes; k++) {
                int[] off = mixOffset(zx[k], grp[k], t, window, decay, recentTie);
                int z = 0;
                int g = 0;
                int from = Math.max(0, t - window);
                for (int s = from; s < t; s++) {
                    int w = periodWeight(t - 1 - s, decay);
                    if (zx[k][s][off[0] + r][off[1] + r][off[2] + r]) {
                        z += w;
                    }
                    if (grp[k][s][off[0] + r][off[1] + r][off[2] + r]) {
                        g += w;
                    }
                }
                if (z > bestZ || (z == bestZ && g > bestG)) {
                    bestZ = z;
                    bestG = g;
                    bestK = k;
                }
            }
            int[] off = mixOffset(zx[bestK], grp[bestK], t, window, decay, recentTie);
            if (zx[bestK][t][off[0] + r][off[1] + r][off[2] + r]) {
                adapt[bucket]++;
            }
            if (grp[bestK][t][off[0] + r][off[1] + r][off[2] + r]) {
                adapt[bucket + 1]++;
            }
        }
        sb.append(String.format(Locale.ROOT, "按近期直选切换  近100 %d直%d组 | 前100 %d直%d组%n",
                adapt[0], adapt[1], adapt[2], adapt[3]));
    }

    private static int[] countMix(boolean[][][][] zx, boolean[][][][] grp, int n, int window,
                                  double decay, boolean recentTie) {
        int[] hit = new int[4];
        int[] froms = {n - 100, n - 200};
        int[] tos = {n, n - 100};
        for (int b = 0; b < froms.length; b++) {
            for (int t = froms[b]; t < tos[b]; t++) {
                int[] off = mixOffset(zx, grp, t, window, decay, recentTie);
                if (zx[t][off[0] + 1][off[1] + 1][off[2] + 1]) {
                    hit[b * 2]++;
                }
                if (grp[t][off[0] + 1][off[1] + 1][off[2] + 1]) {
                    hit[b * 2 + 1]++;
                }
            }
        }
        return hit;
    }

    private static int[] mixOffset(boolean[][][][] zx, boolean[][][][] grp, int end, int window,
                                   double decay, boolean recentTie) {
        int from = Math.max(0, end - window);
        int bestZ = -1;
        int bestG = -1;
        int bestL1 = 99;
        int bestLastZ = -1;
        int bestLastG = -1;
        int bh = 0;
        int bt = 0;
        int bu = 0;
        for (int dh = -1; dh <= 1; dh++) {
            for (int dt = -1; dt <= 1; dt++) {
                for (int du = -1; du <= 1; du++) {
                    int z = 0;
                    int g = 0;
                    int lastZ = -1;
                    int lastG = -1;
                    for (int s = from; s < end; s++) {
                        int w = periodWeight(end - 1 - s, decay);
                        if (zx[s][dh + 1][dt + 1][du + 1]) {
                            z += w;
                            lastZ = s;
                        }
                        if (grp[s][dh + 1][dt + 1][du + 1]) {
                            g += w;
                            lastG = s;
                        }
                    }
                    int l1 = Math.abs(dh) + Math.abs(dt) + Math.abs(du);
                    if (betterShift(z, g, lastZ, lastG, l1, bestZ, bestG, bestLastZ, bestLastG, bestL1, recentTie)) {
                        bestZ = z;
                        bestG = g;
                        bestL1 = l1;
                        bestLastZ = lastZ;
                        bestLastG = lastG;
                        bh = dh;
                        bt = dt;
                        bu = du;
                    }
                }
            }
        }
        return new int[]{bh, bt, bu};
    }

    /** 底稿的冷热窗口也按近期直选挑，不把 3D 遗漏12、排三热30 写死。 */
    private static void modeScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int cacheFrom = Math.max(50, n - 230);
        DigitMode[] modes = {
                DigitMode.HOT8, DigitMode.HOT12, DigitMode.HOT20, DigitMode.HOT30,
                DigitMode.BELL5, DigitMode.BELL8, DigitMode.BELL12, DigitMode.COLD
        };
        int dim = 3;
        boolean[][][][][] zx = new boolean[modes.length][n][dim][dim][dim];
        boolean[][][][][] grp = new boolean[modes.length][n][dim][dim][dim];
        for (int t = cacheFrom; t < n; t++) {
            int ban = code(digits[t - 1]);
            int id = code(digits[t]);
            int gk = groupKey(id);
            for (int k = 0; k < modes.length; k++) {
                double[][] pos = new double[3][10];
                for (int p = 0; p < 3; p++) {
                    pos[p] = modeScore(modes[k], digits, t, p);
                }
                int[] bets = groups20(pos, ban, 3);
                for (int bet : bets) {
                    for (int dh = -1; dh <= 1; dh++) {
                        for (int dt = -1; dt <= 1; dt++) {
                            for (int du = -1; du <= 1; du++) {
                                int sid = shiftId(bet, dh, dt, du, true);
                                if (sid == id) {
                                    zx[k][t][dh + 1][dt + 1][du + 1] = true;
                                }
                                if (groupKey(sid) == gk) {
                                    grp[k][t][dh + 1][dt + 1][du + 1] = true;
                                }
                            }
                        }
                    }
                }
            }
        }
        int window = pl3 ? plWindow : sdWindow;
        double decay = pl3 ? plDecay : sdDecay;
        boolean recentTie = pl3 ? plRecentTie : sdRecentTie;
        sb.append("===== ").append(name).append(" 底稿 =====\n");
        for (int k = 0; k < modes.length; k++) {
            int[] hit = countMix(zx[k], grp[k], n, window, decay, recentTie);
            sb.append(String.format(Locale.ROOT, "%-8s 近100 %d直%d组 | 前100 %d直%d组%n",
                    modes[k], hit[0], hit[1], hit[2], hit[3]));
        }
        int[] adapt = new int[4];
        for (int t = n - 200; t < n; t++) {
            int bucket = t >= n - 100 ? 0 : 2;
            int bestZ = -1;
            int bestG = -1;
            int bestK = 0;
            for (int k = 0; k < modes.length; k++) {
                int[] off = mixOffset(zx[k], grp[k], t, window, decay, recentTie);
                int z = 0;
                int g = 0;
                int from = Math.max(0, t - window);
                for (int s = from; s < t; s++) {
                    int w = periodWeight(t - 1 - s, decay);
                    if (zx[k][s][off[0] + 1][off[1] + 1][off[2] + 1]) {
                        z += w;
                    }
                    if (grp[k][s][off[0] + 1][off[1] + 1][off[2] + 1]) {
                        g += w;
                    }
                }
                if (z > bestZ || (z == bestZ && g > bestG)) {
                    bestZ = z;
                    bestG = g;
                    bestK = k;
                }
            }
            int[] off = mixOffset(zx[bestK], grp[bestK], t, window, decay, recentTie);
            if (zx[bestK][t][off[0] + 1][off[1] + 1][off[2] + 1]) {
                adapt[bucket]++;
            }
            if (grp[bestK][t][off[0] + 1][off[1] + 1][off[2] + 1]) {
                adapt[bucket + 1]++;
            }
        }
        sb.append(String.format(Locale.ROOT, "按近期直选换底  近100 %d直%d组 | 前100 %d直%d组%n",
                adapt[0], adapt[1], adapt[2], adapt[3]));
    }

    public static int[] pool(int[][] digits, boolean pl3, int limit) {
        if (digits == null || digits.length < 40) {
            return new int[0];
        }
        int cap = Math.max(1, Math.min(1000, limit));
        ExpertView ex = expert(digits, pl3);
        if (cap >= 1000) {
            return Arrays.copyOf(ex.order, Math.min(1000, ex.order.length));
        }
        return takeFrom(ex.order, 0, cap, code(digits[digits.length - 1]), cap);
    }

    public static int[][] digitTop(int[][] digits, boolean pl3, int k) {
        int[][] out = new int[3][k];
        if (digits == null || digits.length < 40) {
            return out;
        }
        if (pl3 && k <= 3) {
            int end = digits.length;
            for (int p = 0; p < 3; p++) {
                int[] omit = omission(digits, end, p);
                double[] cold = new double[10];
                for (int x = 0; x < 10; x++) {
                    cold[x] = omit[x];
                }
                int[] top = topK(cold, k);
                System.arraycopy(top, 0, out[p], 0, k);
            }
            return out;
        }
        if (!pl3 && k <= 3) {
            int end = digits.length;
            for (int p = 0; p < 3; p++) {
                int[] top = topK(bellAt(digits, end, p, 12), k);
                System.arraycopy(top, 0, out[p], 0, k);
            }
            return out;
        }
        if (pl3 && k >= 7) {
            int end = digits.length;
            for (int p = 0; p < 3; p++) {
                int[] omit = omission(digits, end, p);
                double[] cold = new double[10];
                for (int x = 0; x < 10; x++) {
                    cold[x] = omit[x];
                }
                int[] top = topK(cold, k);
                System.arraycopy(top, 0, out[p], 0, k);
            }
            return out;
        }
        ExpertView ex = expert(digits, pl3);
        for (int p = 0; p < 3; p++) {
            int[] top = topK(ex.pos[p], k);
            System.arraycopy(top, 0, out[p], 0, k);
        }
        return out;
    }

    public static int[][] shuangDan(int[][] digits, boolean pl3) {
        if (digits == null || digits.length < 40) {
            return new int[3][2];
        }
        int end = digits.length;
        double[][] digit = pl3 ? hot(digits, end, 60) : habit(digits, end);
        return shuang(digit, digits, end);
    }

    /**
     * 3D 七码仍用近 20 期热号。3D 胆码改遗漏靠近 12 期。
     * 排列三七码和胆码都取遗漏最长的号。双胆没有更高命中，保持原配法。
     */
    private static final class ExpertView {
        final double[][] pos;
        final int[] order;
        /** 定位分前三：金胆、次胆、三胆。 */
        final int[] dan;

        ExpertView(double[][] pos, int[] order, int[] dan) {
            this.pos = pos;
            this.order = order;
            this.dan = dan;
        }
    }

    private static ExpertView expert(int[][] d, boolean pl3) {
        int end = d.length;
        int[] last = d[end - 1];
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            double[] src = pl3 ? bellAt(d, end, p, 12) : hotZ(d, end, p, 20);
            System.arraycopy(src, 0, pos[p], 0, 10);
        }
        double[] heat = new double[10];
        for (int p = 0; p < 3; p++) {
            for (int x = 0; x < 10; x++) {
                heat[x] += pos[p][x];
            }
        }
        int[] dan = topK(heat, 3);
        double[] score = new double[1000];
        int lastId = code(last);
        for (int a = 0; a < 10; a++) {
            for (int b = 0; b < 10; b++) {
                for (int c = 0; c < 10; c++) {
                    int id = a * 100 + b * 10 + c;
                    double v = pos[0][a] + pos[1][b] + pos[2][c];
                    if (a == b && b == c) {
                        v -= 4;
                    } else if (a != b && b != c && a != c) {
                        v += 0.12;
                    }
                    if (id == lastId) {
                        v -= 6;
                    }
                    score[id] = v;
                }
            }
        }
        return new ExpertView(pos, rankOrder(score), dan);
    }

    private static int[] expertTen(int[] order, int ban) {
        int[] out = new int[10];
        boolean[] used = new boolean[1000];
        boolean[] usedG = new boolean[1000];
        int[] sumCnt = new int[28];
        int[] headCnt = new int[10];
        int f = 0;
        for (int pass = 0; pass < 2 && f < 10; pass++) {
            for (int id : order) {
                if (f >= 10) {
                    break;
                }
                if (id == ban || used[id] || usedG[groupKey(id)]) {
                    continue;
                }
                int sum = id / 100 + (id / 10) % 10 + id % 10;
                int head = id / 100;
                if (pass == 0 && (sumCnt[sum] >= 3 || headCnt[head] >= 4)) {
                    continue;
                }
                used[id] = true;
                usedG[groupKey(id)] = true;
                sumCnt[sum]++;
                headCnt[head]++;
                out[f++] = id;
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 近 6 期三位合计出现过多的数字。3D 只杀极端过热的 1 个，排三最多杀 2 个。 */
    private static boolean[] killHot(int[][] d, int end, int minCount, int maxKill) {
        int from = Math.max(0, end - 6);
        int[] freq = new int[10];
        for (int i = from; i < end; i++) {
            boolean[] seen = drawSet(d[i]);
            for (int x = 0; x < 10; x++) {
                if (seen[x]) {
                    freq[x]++;
                }
            }
        }
        boolean[] kill = new boolean[10];
        for (int n = 0; n < maxKill; n++) {
            int best = -1;
            int bestC = minCount - 1;
            for (int x = 0; x < 10; x++) {
                if (!kill[x] && freq[x] > bestC) {
                    bestC = freq[x];
                    best = x;
                }
            }
            if (best >= 0) {
                kill[best] = true;
            }
        }
        return kill;
    }

    private static boolean isPrime(int x) {
        return x == 1 || x == 2 || x == 3 || x == 5 || x == 7;
    }

    private static int primeCount(int[][] d, int end, int pos, int w) {
        int from = Math.max(0, end - w);
        int c = 0;
        for (int i = from; i < end; i++) {
            if (isPrime(d[i][pos])) {
                c++;
            }
        }
        return c;
    }

    private static int sideCount(int[][] d, int end, int pos, int w, boolean odd) {
        int from = Math.max(0, end - w);
        int c = 0;
        for (int i = from; i < end; i++) {
            int x = d[i][pos];
            if (odd ? (x % 2 == 1) : (x >= 5)) {
                c++;
            }
        }
        return c;
    }

    private static int[] roadOmit(int[][] d, int end, int pos) {
        int[] om = {end, end, end};
        for (int r = 0; r < 3; r++) {
            for (int i = end - 1; i >= 0; i--) {
                if (d[i][pos] % 3 == r) {
                    om[r] = end - 1 - i;
                    break;
                }
            }
        }
        return om;
    }

    private static int repeatCount(int[][] d, int end, int pos, int w) {
        int from = Math.max(1, end - w);
        int c = 0;
        for (int i = from; i < end; i++) {
            if (d[i][pos] == d[i - 1][pos]) {
                c++;
            }
        }
        return c;
    }

    private static int sumCenter(int lastSum, int prevSum) {
        int delta = lastSum - prevSum;
        if (lastSum <= 7) {
            return Math.min(16, lastSum + 5);
        }
        if (lastSum >= 20) {
            return Math.max(11, lastSum - 5);
        }
        if (delta <= -8) {
            return Math.max(6, lastSum);
        }
        if (delta >= 8) {
            return Math.min(21, lastSum);
        }
        return (int) Math.round(0.45 * lastSum + 0.55 * 13.5);
    }

    private static int spanOf(int[] x) {
        return Math.max(x[0], Math.max(x[1], x[2])) - Math.min(x[0], Math.min(x[1], x[2]));
    }

    private static int zu6Run(int[][] d, int end) {
        int run = 0;
        for (int i = end - 1; i >= 0 && run < 8; i--) {
            int a = d[i][0];
            int b = d[i][1];
            int c = d[i][2];
            if (a != b && b != c && a != c) {
                run++;
            } else {
                break;
            }
        }
        return run;
    }

    private static boolean containsDan(int a, int b, int c, int[] dan) {
        for (int x : dan) {
            if (a == x || b == x || c == x) {
                return true;
            }
        }
        return false;
    }

    private static int[] metaNow(int[][] digits, Strategy st) {
        int n = digits.length;
        int from = Math.max(80, n - 40);
        int rankFrom = Math.max(50, from - 40);
        int[] rankAt = new int[n];
        Arrays.fill(rankAt, -1);
        int[] wins = new int[META_ORDER.length];
        for (int t = rankFrom; t < n; t++) {
            Bundle b = buildBundle(digits, t, st, rankAt);
            int id = code(digits[t]);
            rankAt[t] = indexOf(b.order, id);
            if (t < from) {
                continue;
            }
            for (int m = 0; m < META_ORDER.length; m++) {
                if (has(picks(b, META_ORDER[m]), id)) {
                    wins[m]++;
                }
            }
        }
        int best = 0;
        for (int m = 1; m < wins.length; m++) {
            if (wins[m] > wins[best]) {
                best = m;
            }
        }
        Bundle today = buildBundle(digits, n, st, rankAt);
        return picks(today, META_ORDER[best]);
    }

    private static int[] pastRanks(int[][] digits, Strategy st, int lookback) {
        int n = digits.length;
        int[] rankAt = new int[n];
        Arrays.fill(rankAt, -1);
        int from = Math.max(50, n - lookback);
        for (int t = from; t < n; t++) {
            Bundle b = buildBundle(digits, t, st, null);
            rankAt[t] = indexOf(b.order, code(digits[t]));
        }
        return rankAt;
    }

    private static int[] picks(Bundle b, SanmaPick pick) {
        return switch (pick) {
            case T10 -> b.t10;
            case BOX4 -> b.box4;
            case BOX5 -> b.box5;
            case HAM -> b.hamPicks;
            case B30 -> b.b30 == null ? b.t10 : b.b30;
            case META -> b.box5;
            case COLD10 -> new int[0];
        };
    }

    private static final class Bundle {
        int[] order;
        double[] score;
        double[][] digit;
        int[] t10;
        int[] box4;
        int[] box5;
        int[] hamPicks;
        int[] b30;
    }

    private static Bundle buildBundle(int[][] digits, int end, Strategy st, int[] rankAt) {
        double[][] digit = scoreDigits(st, digits, end);
        double[] score = scoreTickets(digits, end, digit, st);
        int[] order = rankOrder(score);
        int ban = code(digits[end - 1]);
        Bundle b = new Bundle();
        b.order = order;
        b.score = score;
        b.digit = digit;
        b.t10 = distinctFront(order, 10, ban);
        b.box4 = box(digit, score, 4, 10, ban);
        b.box5 = box(digit, score, 5, 10, ban);
        b.hamPicks = hamPick(score, digits[end - 1], 10, ban);
        if (rankAt != null) {
            int lo = bestStart(rankAt, Math.max(0, end - 40), end, 30, 5);
            b.b30 = spread(order, lo, Math.min(1000, lo + 30), 10, ban);
        }
        return b;
    }

    static double[][] scoreDigits(Strategy st, int[][] d, int end) {
        return switch (st) {
            case HOT12 -> hot(d, end, 12);
            case HOT30 -> hot(d, end, 30);
            case HOT60 -> hot(d, end, 60);
            case ADAPT3 -> adaptHot(d, end, 3);
            case ADAPT7 -> adaptHot(d, end, 7);
            case OMIT -> bellAll(d, end);
            case COLD -> coldAll(d, end);
            case TRANS -> transAll(d, end);
            case HABIT -> habit(d, end);
            case BLEND -> blend(d, end, 3);
            case BLEND7 -> blend(d, end, 7);
            case REVERT -> revert(d, end);
            case MIX -> mix(d, end);
        };
    }

    /** 遗漏回补 + 近 30 期冷热。七码吃遗漏，胆码吃热号。 */
    private static double[][] mix(int[][] d, int end) {
        double[][] out = new double[3][10];
        boolean[] set = drawSet(d[end - 1]);
        for (int p = 0; p < 3; p++) {
            double[] hz = hotZ(d, end, p, 30);
            double[] bl = bell(d, end, p);
            double[] tz = transZ(d, end, p);
            int last = d[end - 1][p];
            for (int x = 0; x < 10; x++) {
                out[p][x] = bl[x] + 0.85 * hz[x] + 0.35 * tz[x]
                        + (x == last ? 0.4 : 0)
                        + (isNeigh(last, x) ? 0.35 : 0)
                        + (set[x] && x != last ? 0.25 : 0);
            }
        }
        return out;
    }

    private static double[][] hot(int[][] d, int end, int w) {
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            out[p] = hotZ(d, end, p, w);
        }
        return out;
    }

    private static double[][] adaptHot(int[][] d, int end, int topN) {
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int w = selectWindow(d, end, p, topN);
            out[p] = hotZ(d, end, p, w);
        }
        return out;
    }

    private static double[][] bellAll(int[][] d, int end) {
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            out[p] = bell(d, end, p);
        }
        return out;
    }

    private static double[][] coldAll(int[][] d, int end) {
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(d, end, p);
            for (int x = 0; x < 10; x++) {
                out[p][x] = Math.min(2.0, om[x] / 18.0);
            }
        }
        return out;
    }

    private static double[][] transAll(int[][] d, int end) {
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            out[p] = transZ(d, end, p);
        }
        return out;
    }

    private static double[][] habit(int[][] d, int end) {
        double[][] out = new double[3][10];
        boolean[] set = drawSet(d[end - 1]);
        for (int p = 0; p < 3; p++) {
            double[] hz = hotZ(d, end, p, 12);
            int last = d[end - 1][p];
            for (int x = 0; x < 10; x++) {
                out[p][x] = 0.7 * hz[x]
                        + (x == last ? 1.3 : 0)
                        + (isNeigh(last, x) ? 1.0 : 0)
                        + (set[x] && x != last ? 0.6 : 0);
            }
        }
        return out;
    }

    private static double[][] blend(int[][] d, int end, int topN) {
        double[][] out = new double[3][10];
        boolean[] set = drawSet(d[end - 1]);
        int[] prev = end >= 2 ? d[end - 2] : d[end - 1];
        for (int p = 0; p < 3; p++) {
            int w = selectWindow(d, end, p, topN);
            double[] hz = hotZ(d, end, p, w);
            double[] tz = transZ(d, end, p);
            double[] bl = bell(d, end, p);
            int last = d[end - 1][p];
            for (int x = 0; x < 10; x++) {
                out[p][x] = hz[x]
                        + 0.55 * tz[x]
                        + 0.45 * bl[x]
                        + (x == last ? 0.85 : 0)
                        + (isNeigh(last, x) ? 0.55 : 0)
                        + (set[x] && x != last ? 0.35 : 0)
                        + (x == prev[p] ? 0.25 : 0);
            }
        }
        return out;
    }

    private static double[][] revert(int[][] d, int end) {
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            double[] hz = hotZ(d, end, p, 30);
            double[] bl = bell(d, end, p);
            for (int x = 0; x < 10; x++) {
                out[p][x] = -hz[x] + 0.8 * bl[x];
            }
        }
        return out;
    }

    private static int selectWindow(int[][] d, int end, int pos, int topN) {
        int[] ws = {8, 12, 16, 22, 30, 45, 60, 90};
        int from = Math.max(100, end - 36);
        if (from >= end) {
            return 30;
        }
        int bestW = 30;
        int bestH = -1;
        for (int w : ws) {
            if (w >= end) {
                continue;
            }
            int h = 0;
            for (int t = from; t < end; t++) {
                double[] z = hotZ(d, t, pos, w);
                int actual = d[t][pos];
                for (int x : topK(z, topN)) {
                    if (x == actual) {
                        h++;
                        break;
                    }
                }
            }
            if (h > bestH || (h == bestH && w < bestW)) {
                bestH = h;
                bestW = w;
            }
        }
        return bestW;
    }

    private static double[] hotZ(int[][] d, int end, int pos, int w) {
        int from = Math.max(0, end - w);
        int len = Math.max(1, end - from);
        int[] f = new int[10];
        for (int i = from; i < end; i++) {
            f[d[i][pos]]++;
        }
        double exp = len / 10.0;
        double sd = Math.sqrt(len * 0.1 * 0.9);
        if (sd < 1e-6) {
            sd = 1;
        }
        double[] z = new double[10];
        for (int x = 0; x < 10; x++) {
            z[x] = (f[x] - exp) / sd;
        }
        return z;
    }

    private static double[] transZ(int[][] d, int end, int pos) {
        double[] z = new double[10];
        if (end < 3) {
            return z;
        }
        int last = d[end - 1][pos];
        int from = Math.max(1, end - 60);
        int[] cnt = new int[10];
        int tot = 0;
        for (int i = from; i < end; i++) {
            if (d[i - 1][pos] == last) {
                cnt[d[i][pos]]++;
                tot++;
            }
        }
        if (tot < 6) {
            return z;
        }
        double exp = tot / 10.0;
        double sd = Math.sqrt(tot * 0.1 * 0.9);
        if (sd < 1e-6) {
            sd = 1;
        }
        for (int x = 0; x < 10; x++) {
            z[x] = (cnt[x] - exp) / sd;
        }
        return z;
    }

    /** 遗漏靠近平均遗漏（约 8–10 期）时回补，刚出和极冷都压低。 */
    private static double[] bell(int[][] d, int end, int pos) {
        int[] om = omission(d, end, pos);
        double[] s = new double[10];
        for (int x = 0; x < 10; x++) {
            double u = (om[x] - 8.0) / 5.0;
            s[x] = Math.exp(-0.5 * u * u);
        }
        return s;
    }

    private static int[] omission(int[][] d, int end, int pos) {
        int[] om = new int[10];
        Arrays.fill(om, end);
        boolean[] seen = new boolean[10];
        int found = 0;
        for (int i = end - 1; i >= 0 && found < 10; i--) {
            int x = d[i][pos];
            if (!seen[x]) {
                seen[x] = true;
                om[x] = end - 1 - i;
                found++;
            }
        }
        return om;
    }

    private static double[] scoreTickets(int[][] digits, int end, double[][] digit, Strategy st) {
        int lastId = code(digits[end - 1]);
        boolean[] set = drawSet(digits[end - 1]);
        boolean habit = st == Strategy.HABIT || st == Strategy.BLEND || st == Strategy.BLEND7;
        double[] s = new double[1000];
        for (int a = 0; a < 10; a++) {
            for (int b = 0; b < 10; b++) {
                for (int c = 0; c < 10; c++) {
                    int id = a * 100 + b * 10 + c;
                    double v = digit[0][a] + digit[1][b] + digit[2][c];
                    if (a == b && b == c) {
                        v -= 4.0;
                    } else if (a != b && b != c && a != c) {
                        v += 0.12;
                    }
                    if (habit) {
                        if (hamming(id, lastId) == 1) {
                            v += 1.05;
                        }
                        int share = share(id, set);
                        if (share == 1) {
                            v += 0.35;
                        } else if (share == 2) {
                            v += 0.12;
                        }
                    }
                    if (id == lastId) {
                        v -= 6.0;
                    }
                    s[id] = v;
                }
            }
        }
        return s;
    }

    /**
     * 双胆不用近窗共现：共现追热在回测里只有 15% 左右，低于 3 组不相交双胆的均匀水平。
     * 直接把定位分最高的 6 个数字配成 3 组。
     */
    private static int[][] shuang(double[][] digit, int[][] d, int end) {
        double[] heat = new double[10];
        for (int p = 0; p < 3; p++) {
            for (int x = 0; x < 10; x++) {
                heat[x] += digit[p][x];
            }
        }
        Integer[] order = new Integer[10];
        for (int i = 0; i < 10; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> {
            int c = Double.compare(heat[b], heat[a]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[][] out = new int[3][2];
        for (int g = 0; g < 3; g++) {
            int a = order[g * 2];
            int b = order[g * 2 + 1];
            out[g][0] = Math.min(a, b);
            out[g][1] = Math.max(a, b);
        }
        return out;
    }

    private static int[] box(double[][] digit, double[] score, int k, int n, int ban) {
        int[][] top = new int[3][];
        for (int p = 0; p < 3; p++) {
            top[p] = topK(digit[p], k);
        }
        int m = k * k * k;
        Integer[] ix = new Integer[m];
        int c = 0;
        for (int i = 0; i < k; i++) {
            for (int j = 0; j < k; j++) {
                for (int u = 0; u < k; u++) {
                    ix[c++] = top[0][i] * 100 + top[1][j] * 10 + top[2][u];
                }
            }
        }
        Arrays.sort(ix, (a, b) -> {
            int cmp = Double.compare(score[b], score[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        int[] order = new int[m];
        for (int i = 0; i < m; i++) {
            order[i] = ix[i];
        }
        return distinctFront(order, n, ban);
    }

    private static int[] hamPick(double[] score, int[] last, int n, int ban) {
        Integer[] ix = new Integer[27];
        int c = 0;
        for (int p = 0; p < 3; p++) {
            for (int x = 0; x < 10; x++) {
                if (x == last[p]) {
                    continue;
                }
                int a = last[0];
                int b = last[1];
                int cc = last[2];
                if (p == 0) {
                    a = x;
                } else if (p == 1) {
                    b = x;
                } else {
                    cc = x;
                }
                ix[c++] = a * 100 + b * 10 + cc;
            }
        }
        Arrays.sort(ix, (a, b) -> {
            int cmp = Double.compare(score[b], score[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        int[] order = new int[c];
        for (int i = 0; i < c; i++) {
            order[i] = ix[i];
        }
        return distinctFront(order, n, ban);
    }

    /** 七码立方里均匀撒 10 注，让直选落在定位七码内部。 */
    private static int[] latin7(double[][] digit, int ban) {
        int[][] top = new int[3][];
        for (int p = 0; p < 3; p++) {
            top[p] = topK(digit[p], 7);
        }
        int[] out = new int[10];
        boolean[] used = new boolean[1000];
        boolean[] usedG = new boolean[1000];
        int f = 0;
        for (int i = 0; i < 80 && f < 10; i++) {
            int id = top[0][i % 7] * 100 + top[1][(i * 3) % 7] * 10 + top[2][(i * 5) % 7];
            if (id == ban || used[id] || usedG[groupKey(id)]) {
                continue;
            }
            used[id] = true;
            usedG[groupKey(id)] = true;
            out[f++] = id;
        }
        return Arrays.copyOf(out, f);
    }

    /** 整注遗漏最长的 10 个直选。 */
    private static int[] coldTickets(int[][] digits, int end) {
        int[] seen = new int[1000];
        Arrays.fill(seen, -1);
        for (int i = 0; i < end; i++) {
            seen[code(digits[i])] = i;
        }
        Integer[] idx = new Integer[1000];
        for (int i = 0; i < 1000; i++) {
            idx[i] = i;
        }
        Arrays.sort(idx, (a, b) -> {
            int oa = seen[a] < 0 ? end + 1 : end - seen[a];
            int ob = seen[b] < 0 ? end + 1 : end - seen[b];
            int c = Integer.compare(ob, oa);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[] out = new int[10];
        for (int i = 0; i < 10; i++) {
            out[i] = idx[i];
        }
        return out;
    }

    private static int[] distinctFront(int[] order, int n, int ban) {
        int[] out = new int[n];
        boolean[] usedG = new boolean[1000];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int id : order) {
            if (f >= n) {
                break;
            }
            if (id == ban || used[id]) {
                continue;
            }
            int g = groupKey(id);
            if (usedG[g]) {
                continue;
            }
            usedG[g] = true;
            used[id] = true;
            out[f++] = id;
        }
        if (f < n) {
            for (int id : order) {
                if (f >= n) {
                    break;
                }
                if (id == ban || used[id]) {
                    continue;
                }
                used[id] = true;
                out[f++] = id;
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] spread(int[] order, int lo, int hi, int n, int ban) {
        int width = Math.max(1, hi - lo);
        int[] out = new int[n];
        boolean[] usedG = new boolean[1000];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int b = 0; b < n; b++) {
            int s = lo + (int) ((long) b * width / n);
            int e = lo + (int) ((long) (b + 1) * width / n);
            if (e <= s) {
                e = Math.min(hi, s + 1);
            }
            for (int i = s; i < e && i < order.length; i++) {
                int id = order[i];
                if (id == ban || used[id] || usedG[groupKey(id)]) {
                    continue;
                }
                usedG[groupKey(id)] = true;
                used[id] = true;
                out[f++] = id;
                break;
            }
        }
        for (int i = lo; i < hi && f < n && i < order.length; i++) {
            int id = order[i];
            if (id == ban || used[id] || usedG[groupKey(id)]) {
                continue;
            }
            usedG[groupKey(id)] = true;
            used[id] = true;
            out[f++] = id;
        }
        for (int i = 0; i < order.length && f < n; i++) {
            int id = order[i];
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] takeFrom(int[] order, int lo, int hi, int ban, int cap) {
        int[] out = new int[cap];
        int f = 0;
        int hi2 = Math.min(order.length, hi);
        for (int i = Math.max(0, lo); i < hi2 && f < cap; i++) {
            if (order[i] == ban) {
                continue;
            }
            out[f++] = order[i];
        }
        if (f < cap) {
            for (int i = 0; i < order.length && f < cap; i++) {
                if (i >= lo && i < hi2) {
                    continue;
                }
                if (order[i] == ban) {
                    continue;
                }
                out[f++] = order[i];
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int bestStart(int[] rankAt, int from, int to, int width, int step) {
        int bestLo = 0;
        int best = -1;
        int stride = Math.max(1, step);
        for (int lo = 0; lo + width <= 1000; lo += stride) {
            int h = 0;
            for (int i = from; i < to; i++) {
                int r = rankAt[i];
                if (r >= lo && r < lo + width) {
                    h++;
                }
            }
            if (h > best) {
                best = h;
                bestLo = lo;
            }
        }
        return bestLo;
    }

    private static int[] rankOrder(double[] score) {
        Integer[] idx = new Integer[score.length];
        for (int i = 0; i < score.length; i++) {
            idx[i] = i;
        }
        Arrays.sort(idx, (a, b) -> {
            int c = Double.compare(score[b], score[a]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[] order = new int[score.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = idx[i];
        }
        return order;
    }

    private static int[] topK(double[] s, int k) {
        Integer[] d = new Integer[10];
        for (int i = 0; i < 10; i++) {
            d[i] = i;
        }
        Arrays.sort(d, (a, b) -> {
            int c = Double.compare(s[b], s[a]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[] out = new int[k];
        for (int i = 0; i < k; i++) {
            out[i] = d[i];
        }
        return out;
    }

    private static int indexOf(int[] order, int id) {
        for (int i = 0; i < order.length; i++) {
            if (order[i] == id) {
                return i;
            }
        }
        return 999;
    }

    private static boolean has(int[] a, int id) {
        if (a == null) {
            return false;
        }
        for (int x : a) {
            if (x == id) {
                return true;
            }
        }
        return false;
    }

    private static boolean groupHit(int[] picks, int id) {
        int g = groupKey(id);
        if (picks == null) {
            return false;
        }
        for (int p : picks) {
            if (groupKey(p) == g) {
                return true;
            }
        }
        return false;
    }

    private static int groupKey(int id) {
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

    private static int code(int[] x) {
        return x[0] * 100 + x[1] * 10 + x[2];
    }

    private static boolean[] drawSet(int[] x) {
        boolean[] s = new boolean[10];
        s[x[0]] = true;
        s[x[1]] = true;
        s[x[2]] = true;
        return s;
    }

    private static boolean isNeigh(int last, int d) {
        return d == last - 1 || d == last + 1;
    }

    private static int hamming(int id, int last) {
        int h = 0;
        if (id / 100 != last / 100) {
            h++;
        }
        if ((id / 10) % 10 != (last / 10) % 10) {
            h++;
        }
        if (id % 10 != last % 10) {
            h++;
        }
        return h;
    }

    private static int share(int id, boolean[] lastSet) {
        boolean[] s = new boolean[10];
        s[id / 100] = true;
        s[(id / 10) % 10] = true;
        s[id % 10] = true;
        int c = 0;
        for (int d = 0; d < 10; d++) {
            if (s[d] && lastSet[d]) {
                c++;
            }
        }
        return c;
    }

    private static boolean posHit(double[] score, int actual, int k) {
        for (int x : topK(score, k)) {
            if (x == actual) {
                return true;
            }
        }
        return false;
    }

    private static final class Stat {
        int n;
        int h2;
        int t10;
        int box4;
        int box5;
        int ham;
        int b30;
        int meta;
        int t10b;
        int box4b;
        int box5b;
        int hamb;
        int b30b;
        int metab;
        int g10;
        int gBox;
        int p500;
        int b500;
        int p250;
        int dan;
        int dw;
        int shuang;
        int p500b;
        int b500b;
        int danb;
        int dwb;
        int p1;
        int p3;
        int p7;
        int cover;
        int coverB;
        int cold10;
        int cold10b;
        int shuangB;
    }

    private enum DigitMode {
        BELL5, BELL8, BELL12, COLD, HOT8, HOT12, HOT20, HOT30
    }

    private static double[] bellAt(int[][] d, int end, int pos, int center) {
        int[] om = omission(d, end, pos);
        double[] s = new double[10];
        for (int x = 0; x < 10; x++) {
            double u = (om[x] - center) / 5.0;
            s[x] = Math.exp(-0.5 * u * u);
        }
        return s;
    }

    private static double[] modeScore(DigitMode mode, int[][] d, int end, int pos) {
        return switch (mode) {
            case BELL5 -> bellAt(d, end, pos, 5);
            case BELL8 -> bellAt(d, end, pos, 8);
            case BELL12 -> bellAt(d, end, pos, 12);
            case COLD -> {
                int[] om = omission(d, end, pos);
                double[] s = new double[10];
                for (int x = 0; x < 10; x++) {
                    s[x] = Math.min(2.0, om[x] / 18.0);
                }
                yield s;
            }
            case HOT8 -> hotZ(d, end, pos, 8);
            case HOT12 -> hotZ(d, end, pos, 12);
            case HOT20 -> hotZ(d, end, pos, 20);
            case HOT30 -> hotZ(d, end, pos, 30);
        };
    }

    private static DigitMode pickMode(int[][] d, int end, int pos, int w, int k, boolean pl3) {
        DigitMode[] order = pl3
                ? new DigitMode[]{DigitMode.COLD, DigitMode.BELL12, DigitMode.BELL8, DigitMode.HOT30,
                DigitMode.HOT20, DigitMode.BELL5, DigitMode.HOT12, DigitMode.HOT8}
                : new DigitMode[]{DigitMode.BELL8, DigitMode.BELL12, DigitMode.BELL5, DigitMode.COLD,
                DigitMode.HOT30, DigitMode.HOT20, DigitMode.HOT12, DigitMode.HOT8};
        int from = Math.max(50, end - w);
        DigitMode best = order[0];
        int bestH = -1;
        for (DigitMode mode : order) {
            int h = 0;
            for (int t = from; t < end; t++) {
                if (posHit(modeScore(mode, d, t, pos), d[t][pos], k)) {
                    h++;
                }
            }
            if (h > bestH) {
                bestH = h;
                best = mode;
            }
        }
        return best;
    }

    /** 20 注按组覆盖。how：0 组六+组三前20组各1序，1 只组六前20，2 前10组各2序，3 最高6码的组六复式。 */
    private static void groupSearch(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        DigitMode[] modes = {DigitMode.HOT8, DigitMode.HOT12, DigitMode.HOT20, DigitMode.HOT30,
                DigitMode.BELL8, DigitMode.BELL12, DigitMode.COLD};
        String[] how = {"混合前20组", "只组六前20", "前10组各2序", "热6码组六复式", "6码里前20序"};
        sb.append("===== ").append(name).append(" =====\n");
        for (DigitMode mode : modes) {
            for (int howId = 0; howId < how.length; howId++) {
                sb.append(String.format(Locale.ROOT, "%-18s", mode + " " + how[howId]));
                appendGroupHits(sb, digits, n, pl3, mode, howId, -1);
                sb.append('\n');
            }
        }
        for (int w : new int[]{8, 12, 20, 30, 60}) {
            sb.append(String.format(Locale.ROOT, "%-18s", "出现" + w + " 组六复式"));
            appendGroupHits(sb, digits, n, pl3, null, 3, w);
            sb.append('\n');
        }
    }

    private static void appendGroupHits(StringBuilder sb, int[][] digits, int n, boolean pl3,
                                         DigitMode mode, int howId, int freqW) {
        int[] from = {n - 50, n - 100, n - 200};
        int[] len = {50, 50, 200};
        for (int w = 0; w < from.length; w++) {
            int zx = 0;
            int grp = 0;
            for (int t = from[w]; t < from[w] + len[w]; t++) {
                double[][] pos = freqW > 0 ? presencePos(digits, t, freqW) : new double[3][10];
                if (freqW <= 0) {
                    for (int p = 0; p < 3; p++) {
                        pos[p] = modeScore(mode, digits, t, p);
                    }
                }
                int[] ten = groups20(pos, code(digits[t - 1]), howId);
                int id = code(digits[t]);
                if (has(ten, id)) {
                    zx++;
                }
                if (groupHit(ten, id)) {
                    grp++;
                }
            }
            sb.append(String.format(Locale.ROOT, " %d直%d组", zx, grp));
        }
    }

    private static double[][] presencePos(int[][] d, int end, int w) {
        double[][] s = new double[3][10];
        int from = Math.max(0, end - w);
        for (int i = from; i < end; i++) {
            for (int p = 0; p < 3; p++) {
                s[p][d[i][p]]++;
            }
        }
        return s;
    }

    private static final int SHIFT_R = 3;

    /** 当前三码底稿：3D 遗漏12的6码组六，排三近30热号的6码组六。 */
    private static int[] base20(int[][] digits, int end, boolean pl3) {
        double[][] pos = new double[3][10];
        DigitMode mode = pl3 ? DigitMode.HOT30 : DigitMode.BELL12;
        for (int p = 0; p < 3; p++) {
            pos[p] = modeScore(mode, digits, end, p);
        }
        int ban = end > 0 ? code(digits[end - 1]) : -1;
        return groups20(pos, ban, 3);
    }

    private static int shiftId(int id, int dh, int dt, int du, boolean wrap) {
        int a = id / 100 + dh;
        int b = (id / 10) % 10 + dt;
        int c = id % 10 + du;
        if (wrap) {
            a = Math.floorMod(a, 10);
            b = Math.floorMod(b, 10);
            c = Math.floorMod(c, 10);
        } else if (a < 0 || a > 9 || b < 0 || b > 9 || c < 0 || c > 9) {
            return -1;
        }
        return a * 100 + b * 10 + c;
    }

    private static int[] applyShift(int[] base, int dh, int dt, int du, boolean wrap, boolean half) {
        if (dh == 0 && dt == 0 && du == 0) {
            return Arrays.copyOf(base, base.length);
        }
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        int keep = half ? Math.min(10, base.length) : 0;
        for (int i = 0; i < keep && f < 20; i++) {
            if (base[i] < 0 || used[base[i]]) {
                continue;
            }
            used[base[i]] = true;
            out[f++] = base[i];
        }
        int srcN = half ? keep : base.length;
        for (int i = 0; i < srcN && f < 20; i++) {
            int id = shiftId(base[i], dh, dt, du, wrap);
            if (id < 0 || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
        }
        for (int i = 0; i < base.length && f < 20; i++) {
            if (base[i] < 0 || used[base[i]]) {
                continue;
            }
            used[base[i]] = true;
            out[f++] = base[i];
        }
        return Arrays.copyOf(out, f);
    }

    /** 用窗口内已经开出的号，挑使直选最多的百十个平移。越近的期权重越大。平局先看组选，排三再看最近一次命中。 */
    private static int[] fitShift(int[][] digits, int end, boolean pl3, int window, int radius, boolean wrap) {
        double decay = pl3 ? plDecay : sdDecay;
        boolean recentTie = pl3 ? plRecentTie : sdRecentTie;
        return fitShift(digits, end, pl3, window, radius, wrap, decay, recentTie);
    }

    private static int[] fitShift(int[][] digits, int end, boolean pl3, int window, int radius, boolean wrap,
                                  double decay, boolean recentTie) {
        int from = Math.max(40, end - window);
        int m = end - from;
        int[][] bets = new int[m][];
        int[] draw = new int[m];
        int[] gk = new int[m];
        for (int i = 0; i < m; i++) {
            int s = from + i;
            bets[i] = base20(digits, s, pl3);
            draw[i] = code(digits[s]);
            gk[i] = groupKey(draw[i]);
        }
        int bestZ = -1;
        int bestG = -1;
        int bestL1 = 99;
        int bestLastZ = -1;
        int bestLastG = -1;
        int bh = 0;
        int bt = 0;
        int bu = 0;
        for (int dh = -radius; dh <= radius; dh++) {
            for (int dt = -radius; dt <= radius; dt++) {
                for (int du = -radius; du <= radius; du++) {
                    int z = 0;
                    int g = 0;
                    int lastZ = -1;
                    int lastG = -1;
                    for (int i = 0; i < m; i++) {
                        boolean hz = false;
                        boolean hg = false;
                        for (int bet : bets[i]) {
                            int sid = shiftId(bet, dh, dt, du, wrap);
                            if (sid < 0) {
                                continue;
                            }
                            if (sid == draw[i]) {
                                hz = true;
                            }
                            if (groupKey(sid) == gk[i]) {
                                hg = true;
                            }
                        }
                        int w = periodWeight(m - 1 - i, decay);
                        if (hz) {
                            z += w;
                            lastZ = i;
                        }
                        if (hg) {
                            g += w;
                            lastG = i;
                        }
                    }
                    int l1 = Math.abs(dh) + Math.abs(dt) + Math.abs(du);
                    if (betterShift(z, g, lastZ, lastG, l1, bestZ, bestG, bestLastZ, bestLastG, bestL1, recentTie)) {
                        bestZ = z;
                        bestG = g;
                        bestL1 = l1;
                        bestLastZ = lastZ;
                        bestLastG = lastG;
                        bh = dh;
                        bt = dt;
                        bu = du;
                    }
                }
            }
        }
        return new int[]{bh, bt, bu};
    }

    /** 距今 0 期权重 1000。衰减越小于 1，越只看窗口末端的走势。 */
    private static int periodWeight(int age, double decay) {
        if (decay >= 0.999) {
            return 1000;
        }
        if (age <= 0) {
            return 1000;
        }
        return (int) Math.round(1000.0 * Math.pow(decay, age));
    }

    private static boolean betterShift(int z, int g, int lastZ, int lastG, int l1,
                                       int bestZ, int bestG, int bestLastZ, int bestLastG, int bestL1,
                                       boolean recentTie) {
        if (z != bestZ) {
            return z > bestZ;
        }
        if (g != bestG) {
            return g > bestG;
        }
        if (recentTie) {
            if (lastZ != bestLastZ) {
                return lastZ > bestLastZ;
            }
            if (lastG != bestLastG) {
                return lastG > bestLastG;
            }
        }
        return l1 < bestL1;
    }

    private static void shiftSearch(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int cacheFrom = Math.max(50, n - 270);
        int r = SHIFT_R;
        int dim = r * 2 + 1;
        boolean[][][][] zxAllW = new boolean[n][dim][dim][dim];
        boolean[][][][] grpAllW = new boolean[n][dim][dim][dim];
        boolean[][][][] zxAllC = new boolean[n][dim][dim][dim];
        boolean[][][][] grpAllC = new boolean[n][dim][dim][dim];
        boolean[][][][] zxHeadW = new boolean[n][dim][dim][dim];
        boolean[][][][] grpHeadW = new boolean[n][dim][dim][dim];
        boolean[][][][] zxHeadC = new boolean[n][dim][dim][dim];
        boolean[][][][] grpHeadC = new boolean[n][dim][dim][dim];
        for (int t = cacheFrom; t < n; t++) {
            int[] bets = base20(digits, t, pl3);
            int id = code(digits[t]);
            int gk = groupKey(id);
            markShift(bets, bets.length, id, gk, zxAllW, grpAllW, t, true);
            markShift(bets, bets.length, id, gk, zxAllC, grpAllC, t, false);
            markShift(bets, Math.min(10, bets.length), id, gk, zxHeadW, grpHeadW, t, true);
            markShift(bets, Math.min(10, bets.length), id, gk, zxHeadC, grpHeadC, t, false);
        }
        sb.append("===== ").append(name).append(" =====\n");
        int[] froms = {n - 50, n - 100, n - 200};
        int[] lens = {50, 50, 200};
        sb.append(String.format(Locale.ROOT, "%-28s", "不平移"));
        for (int i = 0; i < froms.length; i++) {
            int z = 0;
            int g = 0;
            for (int t = froms[i]; t < froms[i] + lens[i]; t++) {
                if (zxAllW[t][r][r][r]) {
                    z++;
                }
                if (grpAllW[t][r][r][r]) {
                    g++;
                }
            }
            sb.append(String.format(Locale.ROOT, " %d直%d组", z, g));
        }
        sb.append('\n');
        for (int window : new int[]{8, 12, 16, 20, 24, 30, 40, 50}) {
            for (int radius : new int[]{1, 2, 3}) {
                for (int wrapBit = 0; wrapBit < 2; wrapBit++) {
                    for (int halfBit = 0; halfBit < 2; halfBit++) {
                        boolean wrap = wrapBit == 1;
                        boolean half = halfBit == 1;
                        boolean[][][][] zxAll = wrap ? zxAllW : zxAllC;
                        boolean[][][][] grpAll = wrap ? grpAllW : grpAllC;
                        boolean[][][][] zxHead = wrap ? zxHeadW : zxHeadC;
                        boolean[][][][] grpHead = wrap ? grpHeadW : grpHeadC;
                        String label = "W" + window + " R" + radius + (wrap ? "环" : "截") + (half ? "半" : "全");
                        sb.append(String.format(Locale.ROOT, "%-28s", label));
                        for (int i = 0; i < froms.length; i++) {
                            int z = 0;
                            int g = 0;
                            for (int t = froms[i]; t < froms[i] + lens[i]; t++) {
                                int[] off = bestOffset(zxAll, grpAll, t, window, radius);
                                boolean zero = off[0] == 0 && off[1] == 0 && off[2] == 0;
                                int ih = off[0] + r;
                                int it = off[1] + r;
                                int iu = off[2] + r;
                                boolean hz;
                                boolean hg;
                                if (half && !zero) {
                                    hz = zxHead[t][r][r][r] || zxHead[t][ih][it][iu];
                                    hg = grpHead[t][r][r][r] || grpHead[t][ih][it][iu];
                                } else {
                                    hz = zxAll[t][ih][it][iu];
                                    hg = grpAll[t][ih][it][iu];
                                }
                                if (hz) {
                                    z++;
                                }
                                if (hg) {
                                    g++;
                                }
                            }
                            sb.append(String.format(Locale.ROOT, " %d直%d组", z, g));
                        }
                        sb.append('\n');
                    }
                }
            }
        }
    }

    /** 当期三码里跟上期预测相同的号，有没有开出。 */
    private static void repeatScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = 41;
        int[][] bets = new int[n][];
        for (int t = from - 1; t < n; t++) {
            bets[t] = sanma(Arrays.copyOf(digits, t), pl3);
        }
        sb.append("===== ").append(name).append(" =====\n");
        int[] starts = {n - 50, n - 100, n - 200, from};
        int[] lens = {50, 50, 200, n - from};
        String[] labels = {"近50", "前50", "近200", "全部"};
        for (int w = 0; w < starts.length; w++) {
            int start = Math.max(from, starts[w]);
            int end = w == 1 ? n - 50 : Math.min(n, start + lens[w]);
            if (w == 3) {
                end = n;
            }
            int periods = 0;
            int withDup = 0;
            int dupSlots = 0;
            int zx = 0;
            int grp = 0;
            int freshZx = 0;
            StringBuilder hits = new StringBuilder();
            for (int t = start; t < end; t++) {
                periods++;
                int id = code(digits[t]);
                int gk = groupKey(id);
                boolean dupPeriod = false;
                boolean zxHit = false;
                boolean grpHit = false;
                boolean fresh = false;
                for (int bet : bets[t]) {
                    if (!has(bets[t - 1], bet)) {
                        if (bet == id) {
                            fresh = true;
                        }
                        continue;
                    }
                    dupPeriod = true;
                    dupSlots++;
                    if (bet == id) {
                        zxHit = true;
                    }
                    if (groupKey(bet) == gk) {
                        grpHit = true;
                    }
                }
                if (dupPeriod) {
                    withDup++;
                }
                if (zxHit) {
                    zx++;
                    hits.append(String.format(Locale.ROOT, " 直选 t=%d %03d", t, id));
                } else if (grpHit) {
                    grp++;
                    hits.append(String.format(Locale.ROOT, " 组选 t=%d %03d", t, id));
                }
                if (fresh) {
                    freshZx++;
                }
            }
            sb.append(String.format(Locale.ROOT,
                    "%s 期数%d 有重复%d期 重复号%d个 | 重复号直选%d 组选%d | 非重复号直选%d%n",
                    labels[w], periods, withDup, dupSlots, zx, grp, freshZx));
            if (hits.length() > 0 && hits.length() < 500) {
                sb.append("  命中").append(hits).append('\n');
            }
        }
    }

    /** 窗口从 10 试到 100，半径和环移与线上一致。 */
    private static void windowScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int cacheFrom = Math.max(50, n - 320);
        int r = SHIFT_R;
        int dim = r * 2 + 1;
        boolean[][][][] zx = new boolean[n][dim][dim][dim];
        boolean[][][][] grp = new boolean[n][dim][dim][dim];
        for (int t = cacheFrom; t < n; t++) {
            int[] bets = base20(digits, t, pl3);
            int id = code(digits[t]);
            markShift(bets, bets.length, id, groupKey(id), zx, grp, t, true);
        }
        int bestW = 10;
        int best50z = -1;
        int best50g = -1;
        int best200z = -1;
        int[] froms = {n - 50, n - 100, n - 200};
        int[] lens = {50, 50, 200};
        sb.append("===== ").append(name).append(" =====\n");
        for (int window = 10; window <= 100; window++) {
            int[] hit = new int[6];
            for (int i = 0; i < froms.length; i++) {
                for (int t = froms[i]; t < froms[i] + lens[i]; t++) {
                    int[] off = bestOffset(zx, grp, t, window, 1);
                    int ih = off[0] + r;
                    int it = off[1] + r;
                    int iu = off[2] + r;
                    if (zx[t][ih][it][iu]) {
                        hit[i * 2]++;
                    }
                    if (grp[t][ih][it][iu]) {
                        hit[i * 2 + 1]++;
                    }
                }
            }
            sb.append(String.format(Locale.ROOT, "W%3d 近50 %d直%d组 | 前50 %d直%d组 | 近200 %d直%d组%n",
                    window, hit[0], hit[1], hit[2], hit[3], hit[4], hit[5]));
            boolean better = hit[0] > best50z
                    || (hit[0] == best50z && hit[1] > best50g)
                    || (hit[0] == best50z && hit[1] == best50g && hit[4] > best200z);
            if (better) {
                bestW = window;
                best50z = hit[0];
                best50g = hit[1];
                best200z = hit[4];
            }
        }
        sb.append(String.format(Locale.ROOT, "留下 W=%d 近50 %d直%d组 近200直选 %d%n",
                bestW, best50z, best50g, best200z));
    }

    private static void markShift(int[] bets, int nBet, int id, int gk,
                                  boolean[][][][] zx, boolean[][][][] grp, int t, boolean wrap) {
        int r = SHIFT_R;
        for (int i = 0; i < nBet; i++) {
            for (int dh = -r; dh <= r; dh++) {
                for (int dt = -r; dt <= r; dt++) {
                    for (int du = -r; du <= r; du++) {
                        int sid = shiftId(bets[i], dh, dt, du, wrap);
                        if (sid < 0) {
                            continue;
                        }
                        if (sid == id) {
                            zx[t][dh + r][dt + r][du + r] = true;
                        }
                        if (groupKey(sid) == gk) {
                            grp[t][dh + r][dt + r][du + r] = true;
                        }
                    }
                }
            }
        }
    }

    private static int[] bestOffset(boolean[][][][] zx, boolean[][][][] grp, int end, int window, int radius) {
        int from = Math.max(0, end - window);
        int bestZ = -1;
        int bestG = -1;
        int bestL1 = 99;
        int bh = 0;
        int bt = 0;
        int bu = 0;
        int r = SHIFT_R;
        for (int dh = -radius; dh <= radius; dh++) {
            for (int dt = -radius; dt <= radius; dt++) {
                for (int du = -radius; du <= radius; du++) {
                    int z = 0;
                    int g = 0;
                    for (int s = from; s < end; s++) {
                        if (zx[s][dh + r][dt + r][du + r]) {
                            z++;
                        }
                        if (grp[s][dh + r][dt + r][du + r]) {
                            g++;
                        }
                    }
                    int l1 = Math.abs(dh) + Math.abs(dt) + Math.abs(du);
                    if (z > bestZ || (z == bestZ && g > bestG) || (z == bestZ && g == bestG && l1 < bestL1)) {
                        bestZ = z;
                        bestG = g;
                        bestL1 = l1;
                        bh = dh;
                        bt = dt;
                        bu = du;
                    }
                }
            }
        }
        return new int[]{bh, bt, bu};
    }

    /** 与线上 fitShift 同一套权重：直选优先，组选其次，再看窗口末端最近一次命中。 */
    private static int[] bestOffsetWeighted(boolean[][][][] zx, boolean[][][][] grp, int end, int window,
                                            int radius, double decay, boolean recentTie) {
        int from = Math.max(0, end - window);
        int bestZ = -1;
        int bestG = -1;
        int bestL1 = 99;
        int bestLastZ = -1;
        int bestLastG = -1;
        int bh = 0;
        int bt = 0;
        int bu = 0;
        int r = SHIFT_R;
        for (int dh = -radius; dh <= radius; dh++) {
            for (int dt = -radius; dt <= radius; dt++) {
                for (int du = -radius; du <= radius; du++) {
                    int z = 0;
                    int g = 0;
                    int lastZ = -1;
                    int lastG = -1;
                    for (int s = from; s < end; s++) {
                        int w = periodWeight(end - 1 - s, decay);
                        if (zx[s][dh + r][dt + r][du + r]) {
                            z += w;
                            lastZ = s;
                        }
                        if (grp[s][dh + r][dt + r][du + r]) {
                            g += w;
                            lastG = s;
                        }
                    }
                    int l1 = Math.abs(dh) + Math.abs(dt) + Math.abs(du);
                    if (betterShift(z, g, lastZ, lastG, l1, bestZ, bestG, bestLastZ, bestLastG, bestL1, recentTie)) {
                        bestZ = z;
                        bestG = g;
                        bestL1 = l1;
                        bestLastZ = lastZ;
                        bestLastG = lastG;
                        bh = dh;
                        bt = dt;
                        bu = du;
                    }
                }
            }
        }
        return new int[]{bh, bt, bu};
    }

    private static int[] packTrend(boolean[] hz, boolean[] hg, int n) {
        int[] out = new int[10];
        int[] from = {n - 10, n - 10, n - 20, n - 20, n - 30, n - 30, n - 50, n - 50, n - 100, n - 100};
        int[] to = {n, n, n, n, n, n, n, n, n - 50, n - 50};
        for (int i = 0; i < from.length; i++) {
            int hit = 0;
            boolean direct = i % 2 == 0;
            for (int t = from[i]; t < to[i]; t++) {
                if (direct ? hz[t] : hg[t]) {
                    hit++;
                }
            }
            out[i] = hit;
        }
        return out;
    }

    private static boolean betterTrend(int[] a, int[] b) {
        int[] order = {4, 5, 2, 3, 0, 1, 6, 7};
        for (int i : order) {
            if (a[i] != b[i]) {
                return a[i] > b[i];
            }
        }
        return false;
    }

    private static String trendText(int[] hit) {
        return String.format(Locale.ROOT, "近10 %d直%d组 | 近20 %d直%d组 | 近30 %d直%d组 | 近50 %d直%d组 | 前50 %d直%d组",
                hit[0], hit[1], hit[2], hit[3], hit[4], hit[5], hit[6], hit[7], hit[8], hit[9]);
    }

    private static int[] trendHitsOf(boolean[][][][] zx, boolean[][][][] grp, int n,
                                     int[] dh, int[] dt, int[] du) {
        boolean[] hz = new boolean[n];
        boolean[] hg = new boolean[n];
        int r = SHIFT_R;
        for (int t = n - 100; t < n; t++) {
            hz[t] = zx[t][dh[t] + r][dt[t] + r][du[t] + r];
            hg[t] = grp[t][dh[t] + r][dt[t] + r][du[t] + r];
        }
        return packTrend(hz, hg, n);
    }

    private static int[] adaptiveHitsOf(boolean[][][][] zx, boolean[][][][] grp, int n, int[] windows,
                                        int trend, int[][] dh, int[][] dt, int[][] du) {
        boolean[] hz = new boolean[n];
        boolean[] hg = new boolean[n];
        int r = SHIFT_R;
        for (int t = n - 100; t < n; t++) {
            int w = pickWindow(zx, grp, t, windows, trend, dh, dt, du);
            hz[t] = zx[t][dh[w][t] + r][dt[w][t] + r][du[w][t] + r];
            hg[t] = grp[t][dh[w][t] + r][dt[w][t] + r][du[w][t] + r];
        }
        return packTrend(hz, hg, n);
    }

    private static int pickWindow(boolean[][][][] zx, boolean[][][][] grp, int end, int[] windows, int trend,
                                  int[][] dh, int[][] dt, int[][] du) {
        int bestW = windows[0];
        int bestZ = -1;
        int bestG = -1;
        int bestZ10 = -1;
        int bestG10 = -1;
        int r = SHIFT_R;
        int from = Math.max(0, end - trend);
        int recentFrom = Math.max(from, end - 10);
        for (int w : windows) {
            int z = 0;
            int g = 0;
            int z10 = 0;
            int g10 = 0;
            for (int s = from; s < end; s++) {
                boolean hz = zx[s][dh[w][s] + r][dt[w][s] + r][du[w][s] + r];
                boolean hg = grp[s][dh[w][s] + r][dt[w][s] + r][du[w][s] + r];
                if (hz) {
                    z++;
                }
                if (hg) {
                    g++;
                }
                if (s >= recentFrom) {
                    if (hz) {
                        z10++;
                    }
                    if (hg) {
                        g10++;
                    }
                }
            }
            boolean better = z > bestZ || (z == bestZ && g > bestG)
                    || (z == bestZ && g == bestG && z10 > bestZ10)
                    || (z == bestZ && g == bestG && z10 == bestZ10 && g10 > bestG10)
                    || (z == bestZ && g == bestG && z10 == bestZ10 && g10 == bestG10 && w < bestW);
            if (better) {
                bestZ = z;
                bestG = g;
                bestZ10 = z10;
                bestG10 = g10;
                bestW = w;
            }
        }
        return bestW;
    }

    /** 窗口 6 到 60。按近30直选、近30组选、近20直选、近20组选留下，直选优先于组选。 */
    private static void trendScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int cacheFrom = Math.max(50, n - 360);
        int r = SHIFT_R;
        int dim = r * 2 + 1;
        boolean[][][][] zx = new boolean[n][dim][dim][dim];
        boolean[][][][] grp = new boolean[n][dim][dim][dim];
        for (int t = cacheFrom; t < n; t++) {
            int[] bets = base20(digits, t, pl3);
            markShift(bets, bets.length, code(digits[t]), groupKey(code(digits[t])), zx, grp, t, true);
        }
        int span = 160;
        int w0 = 6;
        int wN = 60;
        double[] decays = {0.60, 0.75, 0.85, 0.92, 1.0};
        int[][][][] dh = new int[decays.length][2][wN + 1][n];
        int[][][][] dt = new int[decays.length][2][wN + 1][n];
        int[][][][] du = new int[decays.length][2][wN + 1][n];
        for (int di = 0; di < decays.length; di++) {
            boolean[] ties = decays[di] >= 0.999 ? new boolean[]{false, true} : new boolean[]{true};
            for (boolean recentTie : ties) {
                int ti = recentTie ? 1 : 0;
                for (int window = w0; window <= wN; window++) {
                    for (int t = n - span; t < n; t++) {
                        int[] off = bestOffsetWeighted(zx, grp, t, window, 1, decays[di], recentTie);
                        dh[di][ti][window][t] = off[0];
                        dt[di][ti][window][t] = off[1];
                        du[di][ti][window][t] = off[2];
                    }
                }
            }
        }
        int curW = pl3 ? 12 : 35;
        int[] current = trendHitsOf(zx, grp, n, dh[4][0][curW], dt[4][0][curW], du[4][0][curW]);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append(String.format(Locale.ROOT, "当前 W%d 衰减1 %s%n", curW, trendText(current)));
        int[] best = current;
        String bestLabel = "当前 W" + curW;
        for (int di = 0; di < decays.length; di++) {
            boolean[] ties = decays[di] >= 0.999 ? new boolean[]{false, true} : new boolean[]{true};
            for (boolean recentTie : ties) {
                int ti = recentTie ? 1 : 0;
                sb.append(String.format(Locale.ROOT, "---- 衰减%.2f %s ----%n", decays[di], recentTie ? "近端平局" : "小平移平局"));
                for (int window = w0; window <= wN; window++) {
                    int[] hit = trendHitsOf(zx, grp, n, dh[di][ti][window], dt[di][ti][window], du[di][ti][window]);
                    String label = String.format(Locale.ROOT, "W%02d 衰减%.2f%s", window, decays[di], recentTie ? "近" : "平");
                    sb.append(String.format(Locale.ROOT, "%-16s %s%n", label, trendText(hit)));
                    if (betterTrend(hit, best)) {
                        best = hit;
                        bestLabel = label;
                    }
                }
            }
        }
        int[] adaptWindows = {6, 8, 10, 12, 14, 16, 20, 24, 30, 35, 40, 50};
        sb.append("---- 按最近走势挑窗口 ----\n");
        for (int trend : new int[]{12, 16, 20, 24, 30}) {
            for (int di = 0; di < decays.length; di++) {
                if (decays[di] != 0.75 && decays[di] != 0.85 && decays[di] != 1.0) {
                    continue;
                }
                int[] hit = adaptiveHitsOf(zx, grp, n, adaptWindows, trend, dh[di][1], dt[di][1], du[di][1]);
                String label = String.format(Locale.ROOT, "自适应L%d 衰减%.2f", trend, decays[di]);
                sb.append(String.format(Locale.ROOT, "%-16s %s%n", label, trendText(hit)));
                if (betterTrend(hit, best)) {
                    best = hit;
                    bestLabel = label;
                }
            }
        }
        sb.append("留下 ").append(bestLabel).append("  ").append(trendText(best)).append('\n');
    }

    private static int[] groups20(double[][] pos, int ban, int how) {
        if (how == 3 || how == 4) {
            double[] heat = new double[10];
            for (int p = 0; p < 3; p++) {
                for (int x = 0; x < 10; x++) {
                    heat[x] += pos[p][x];
                }
            }
            int[] six = topK(heat, 6);
            if (how == 3) {
                return zu6Of(six, pos, ban);
            }
            return topOrdersIn(six, pos, ban);
        }
        boolean zu3 = how != 1;
        int takeGroups = how == 2 ? 10 : 20;
        int perms = how == 2 ? 2 : 1;
        int[] id1 = new int[220];
        int[] id2 = new int[220];
        double[] score = new double[220];
        int n = 0;
        if (zu3) {
            for (int pair = 0; pair < 10; pair++) {
                for (int single = 0; single < 10; single++) {
                    if (pair == single) {
                        continue;
                    }
                    int[] seq = bestZu3(pair, single, pos);
                    id1[n] = seq[0];
                    id2[n] = seq[1];
                    score[n] = seqScore(seq[0], pos);
                    n++;
                }
            }
        }
        for (int a = 0; a < 8; a++) {
            for (int b = a + 1; b < 9; b++) {
                for (int c = b + 1; c < 10; c++) {
                    int[] seq = bestZu6(a, b, c, pos);
                    id1[n] = seq[0];
                    id2[n] = seq[1];
                    score[n] = seqScore(seq[0], pos);
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[n];
        for (int i = 0; i < n; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (x, y) -> {
            int cmp = Double.compare(score[y], score[x]);
            return cmp != 0 ? cmp : Integer.compare(id1[x], id1[y]);
        });
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        int g = 0;
        for (int i = 0; i < n && g < takeGroups && f < 20; i++) {
            int id = id1[ix[i]];
            int alt = id2[ix[i]];
            if (id == ban) {
                id = alt;
            }
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
            g++;
            if (perms > 1 && f < 20 && alt != ban && alt >= 0 && !used[alt]) {
                used[alt] = true;
                out[f++] = alt;
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] zu6Of(int[] six, double[][] pos, int ban) {
        int[] ids = new int[20];
        double[] score = new double[20];
        int n = 0;
        for (int i = 0; i < six.length; i++) {
            for (int j = i + 1; j < six.length; j++) {
                for (int k = j + 1; k < six.length; k++) {
                    int[] seq = bestZu6(six[i], six[j], six[k], pos);
                    int id = seq[0] == ban ? seq[1] : seq[0];
                    ids[n] = id;
                    score[n] = seqScore(id, pos);
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[n];
        for (int i = 0; i < n; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (a, b) -> {
            int cmp = Double.compare(score[b], score[a]);
            return cmp != 0 ? cmp : Integer.compare(ids[a], ids[b]);
        });
        int[] out = new int[Math.min(20, n)];
        for (int i = 0; i < out.length; i++) {
            out[i] = ids[ix[i]];
        }
        return out;
    }

    /** 6 个数字里的全部顺序，按定位分取前 20，用来补直选。 */
    private static int[] topOrdersIn(int[] six, double[][] pos, int ban) {
        int m = six.length;
        int[] ids = new int[m * m * m];
        double[] score = new double[ids.length];
        int n = 0;
        for (int i = 0; i < m; i++) {
            for (int j = 0; j < m; j++) {
                for (int k = 0; k < m; k++) {
                    if (i == j && j == k) {
                        continue;
                    }
                    int id = six[i] * 100 + six[j] * 10 + six[k];
                    ids[n] = id;
                    score[n] = seqScore(id, pos);
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[n];
        for (int i = 0; i < n; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (a, b) -> {
            int cmp = Double.compare(score[b], score[a]);
            return cmp != 0 ? cmp : Integer.compare(ids[a], ids[b]);
        });
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < n && f < 20; i++) {
            int id = ids[ix[i]];
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] bestZu6(int a, int b, int c, double[][] pos) {
        int[] d = {a, b, c};
        int best = -1;
        int second = -1;
        double bestS = -1e18;
        double secondS = -1e18;
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                if (j == i) {
                    continue;
                }
                int k = 3 - i - j;
                int id = d[i] * 100 + d[j] * 10 + d[k];
                double s = seqScore(id, pos);
                if (s > bestS) {
                    second = best;
                    secondS = bestS;
                    best = id;
                    bestS = s;
                } else if (s > secondS) {
                    second = id;
                    secondS = s;
                }
            }
        }
        return new int[]{best, second};
    }

    private static int[] bestZu3(int pair, int single, double[][] pos) {
        int[] ids = {
                pair * 100 + pair * 10 + single,
                pair * 100 + single * 10 + pair,
                single * 100 + pair * 10 + pair
        };
        int best = ids[0];
        int second = ids[1];
        double bestS = seqScore(ids[0], pos);
        double secondS = -1e18;
        for (int i = 1; i < 3; i++) {
            double s = seqScore(ids[i], pos);
            if (s > bestS) {
                second = best;
                secondS = bestS;
                best = ids[i];
                bestS = s;
            } else if (s > secondS) {
                second = ids[i];
                secondS = s;
            }
        }
        return new int[]{best, second};
    }

    private static double seqScore(int id, double[][] pos) {
        if (id < 0) {
            return -1e18;
        }
        return pos[0][id / 100] + pos[1][(id / 10) % 10] + pos[2][id % 10];
    }

    /** 三码只换定位底和复式形状，七码大底仍走 expert。 */
    private static void boxModels(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        DigitMode[] modes = {DigitMode.BELL8, DigitMode.BELL12, DigitMode.HOT8, DigitMode.HOT12,
                DigitMode.HOT20, DigitMode.HOT30, DigitMode.COLD};
        int[][] shapes = {{2, 2, 2}, {1, 3, 3}, {1, 5, 2}, {2, 3, 2}};
        sb.append("===== ").append(name).append(" =====\n");
        for (DigitMode mode : modes) {
            for (int[] shape : shapes) {
                sb.append(mode).append(String.format(Locale.ROOT, " 百%d十%d个%d", shape[0], shape[1], shape[2]));
                for (int eval : new int[]{30, 50, 80, 200}) {
                    int hit = 0;
                    int grp = 0;
                    int from = n - eval;
                    for (int t = from; t < n; t++) {
                        double[][] pos = new double[3][10];
                        for (int p = 0; p < 3; p++) {
                            pos[p] = modeScore(mode, digits, t, p);
                        }
                        int id = code(digits[t]);
                        int[] ten = boxTen(pos, digitOrder(pos), code(digits[t - 1]), shape[0], shape[1], shape[2]);
                        if (has(ten, id)) {
                            hit++;
                        }
                        if (groupHit(ten, id)) {
                            grp++;
                        }
                    }
                    sb.append(String.format(Locale.ROOT, "/%d:%d直%d组", eval, hit, grp));
                }
                sb.append('\n');
            }
        }
        for (int w : new int[]{24, 40, 60}) {
            sb.append("走前").append(w).append(" 百2十2个2");
            for (int eval : new int[]{30, 50, 80, 200}) {
                int hit = 0;
                int grp = 0;
                int from = n - eval;
                for (int t = from; t < n; t++) {
                    double[][] pos = new double[3][10];
                    for (int p = 0; p < 3; p++) {
                        DigitMode mode = pickMode(digits, t, p, w, 2, pl3);
                        pos[p] = modeScore(mode, digits, t, p);
                    }
                    int id = code(digits[t]);
                    int[] ten = boxTen(pos, digitOrder(pos), code(digits[t - 1]), 2, 2, 2);
                    if (has(ten, id)) {
                        hit++;
                    }
                    if (groupHit(ten, id)) {
                        grp++;
                    }
                }
                sb.append(String.format(Locale.ROOT, "/%d:%d直%d组", eval, hit, grp));
            }
            sb.append('\n');
        }
    }

    private static int[] digitOrder(double[][] pos) {
        double[] score = new double[1000];
        for (int a = 0; a < 10; a++) {
            for (int b = 0; b < 10; b++) {
                for (int c = 0; c < 10; c++) {
                    score[a * 100 + b * 10 + c] = pos[0][a] + pos[1][b] + pos[2][c];
                }
            }
        }
        return rankOrder(score);
    }

    /** 三码 10 注对开奖：顺序、分位差、以及几种按差修正的取法。 */
    private static void sanmaGap(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        sb.append("===== ").append(name).append(" =====\n");
        for (int eval : new int[]{50, 200}) {
            int from = n - eval;
            int direct = 0;
            int groupOnly = 0;
            int[] bestHam = new int[4];
            int[] posExact = new int[3];
            int[] posD1 = new int[3];
            int[] posD2 = new int[3];
            int[] posD3 = new int[3];
            int twoPos = 0;
            int anyAllPos = 0;
            int permInTop40 = 0;
            int exactRankSum = 0;
            int exactRankN = 0;
            for (int t = from; t < n; t++) {
                int[][] hist = Arrays.copyOf(digits, t);
                ExpertView ex = expert(hist, pl3);
                int id = code(digits[t]);
                int ban = code(digits[t - 1]);
                int[] ten = expertTen(ex.order, ban);
                if (has(ten, id)) {
                    direct++;
                } else if (groupHit(ten, id)) {
                    groupOnly++;
                }
                int close = -1;
                int closeHam = 4;
                int closeAbs = 99;
                boolean[] seenPos = new boolean[3];
                for (int bet : ten) {
                    int ham = hamming(bet, id);
                    int abs = absDiff(bet, id);
                    if (ham < closeHam || (ham == closeHam && abs < closeAbs)) {
                        close = bet;
                        closeHam = ham;
                        closeAbs = abs;
                    }
                    if (bet / 100 == digits[t][0]) {
                        seenPos[0] = true;
                    }
                    if ((bet / 10) % 10 == digits[t][1]) {
                        seenPos[1] = true;
                    }
                    if (bet % 10 == digits[t][2]) {
                        seenPos[2] = true;
                    }
                }
                if (closeHam <= 3) {
                    bestHam[closeHam]++;
                }
                if (close >= 0) {
                    int[] bd = {close / 100, (close / 10) % 10, close % 10};
                    int same = 0;
                    for (int p = 0; p < 3; p++) {
                        int diff = Math.abs(bd[p] - digits[t][p]);
                        if (diff == 0) {
                            posExact[p]++;
                            same++;
                        } else if (diff == 1) {
                            posD1[p]++;
                        } else if (diff == 2) {
                            posD2[p]++;
                        } else {
                            posD3[p]++;
                        }
                    }
                    if (same >= 2) {
                        twoPos++;
                    }
                }
                if (seenPos[0] && seenPos[1] && seenPos[2]) {
                    anyAllPos++;
                }
                int exactRank = indexOf(ex.order, id);
                if (exactRank >= 0 && exactRank < 40) {
                    exactRankN++;
                    exactRankSum += exactRank;
                }
                int g = groupKey(id);
                boolean perm = false;
                for (int i = 0; i < 40 && i < ex.order.length; i++) {
                    if (groupKey(ex.order[i]) == g && ex.order[i] != id) {
                        perm = true;
                        break;
                    }
                }
                if (perm && !has(ten, id)) {
                    permInTop40++;
                }
            }
            sb.append(String.format(Locale.ROOT,
                    "近%d 直选%d 只对了顺序%d | 最近一注汉明0/1/2/3=%d/%d/%d/%d | 两位对%d | 三位都在10注里%d | 正序在前40名%d%n",
                    eval, direct, groupOnly, bestHam[0], bestHam[1], bestHam[2], bestHam[3], twoPos, anyAllPos, exactRankN));
            sb.append(String.format(Locale.ROOT,
                    "  最近一注 百位 对%d 差1=%d 差2=%d 差3+=%d | 十位 对%d 差1=%d 差2=%d 差3+=%d | 个位 对%d 差1=%d 差2=%d 差3+=%d%n",
                    posExact[0], posD1[0], posD2[0], posD3[0],
                    posExact[1], posD1[1], posD2[1], posD3[1],
                    posExact[2], posD1[2], posD2[2], posD3[2]));
            if (exactRankN > 0) {
                sb.append(String.format(Locale.ROOT, "  正序落在前40时的平均名次 %.1f%n", exactRankSum / (double) exactRankN));
            }
        }
        String[] pickers = {"原10注", "同组最多2个序", "同组最多3个序", "头名+差1位", "头两名各带差1", "前10名不拆组"};
        sb.append("取法");
        for (int kind = 0; kind < pickers.length; kind++) {
            sb.append(' ').append(pickers[kind]);
            for (int eval : new int[]{30, 50, 80, 200}) {
                int hit = 0;
                int grp = 0;
                int from = n - eval;
                for (int t = from; t < n; t++) {
                    ExpertView ex = expert(Arrays.copyOf(digits, t), pl3);
                    int id = code(digits[t]);
                    int[] ten = pickTen(ex.order, code(digits[t - 1]), kind);
                    if (has(ten, id)) {
                        hit++;
                    }
                    if (groupHit(ten, id)) {
                        grp++;
                    }
                }
                sb.append(String.format(Locale.ROOT, "/%d:%d直%d组", eval, hit, grp));
            }
            sb.append('\n');
        }
    }

    private static int absDiff(int bet, int id) {
        return Math.abs(bet / 100 - id / 100)
                + Math.abs((bet / 10) % 10 - (id / 10) % 10)
                + Math.abs(bet % 10 - id % 10);
    }

    private static int[] pickTen(int[] order, int ban, int kind) {
        if (kind == 0) {
            return expertTen(order, ban);
        }
        if (kind == 5) {
            int[] out = new int[10];
            int f = 0;
            for (int id : order) {
                if (id == ban) {
                    continue;
                }
                out[f++] = id;
                if (f == 10) {
                    break;
                }
            }
            return out;
        }
        if (kind == 1 || kind == 2) {
            int cap = kind == 1 ? 2 : 3;
            int[] out = new int[10];
            boolean[] used = new boolean[1000];
            int[] gCnt = new int[1000];
            int f = 0;
            for (int id : order) {
                if (f >= 10 || id == ban || used[id]) {
                    continue;
                }
                int g = groupKey(id);
                if (gCnt[g] >= cap) {
                    continue;
                }
                used[id] = true;
                gCnt[g]++;
                out[f++] = id;
            }
            return Arrays.copyOf(out, f);
        }
        int seeds = kind == 3 ? 1 : 2;
        int per = kind == 3 ? 9 : 4;
        int[] out = new int[10];
        boolean[] used = new boolean[1000];
        int f = 0;
        int takenSeed = 0;
        for (int id : order) {
            if (takenSeed >= seeds || f >= 10) {
                break;
            }
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
            takenSeed++;
            int[] neigh = neighByRank(order, id, ban, used, Math.min(per, 10 - f));
            for (int nb : neigh) {
                if (f >= 10) {
                    break;
                }
                out[f++] = nb;
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 百位较准、十位个位差得远时，用定位复式把 10 注铺在十位和个位上。 */
    private static void boxProbe(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int[][] shapes = {
                {1, 3, 3}, {1, 2, 5}, {1, 5, 2}, {2, 2, 2}, {2, 3, 3}, {1, 4, 4},
                {2, 4, 2}, {3, 3, 3}, {1, 1, 1}
        };
        sb.append("===== ").append(name).append(" 定位复式 =====\n");
        for (int eval : new int[]{50, 200}) {
            int from = n - eval;
            int[] posHit = new int[3];
            int[] pos2 = new int[3];
            int draws = 0;
            for (int t = from; t < n; t++) {
                ExpertView ex = expert(Arrays.copyOf(digits, t), pl3);
                draws++;
                for (int p = 0; p < 3; p++) {
                    int[] top = topK(ex.pos[p], 2);
                    if (top[0] == digits[t][p]) {
                        posHit[p]++;
                    }
                    if (top[0] == digits[t][p] || top[1] == digits[t][p]) {
                        pos2[p]++;
                    }
                }
            }
            sb.append(String.format(Locale.ROOT, "近%d 定位第1 百%d 十%d 个%d | 前2 百%d 十%d 个%d / %d%n",
                    eval, posHit[0], posHit[1], posHit[2], pos2[0], pos2[1], pos2[2], draws));
        }
        for (int[] shape : shapes) {
            sb.append(String.format(Locale.ROOT, "百%d十%d个%d", shape[0], shape[1], shape[2]));
            for (int eval : new int[]{30, 50, 80, 200}) {
                int hit = 0;
                int grp = 0;
                int from = n - eval;
                for (int t = from; t < n; t++) {
                    ExpertView ex = expert(Arrays.copyOf(digits, t), pl3);
                    int id = code(digits[t]);
                    int[] ten = boxTen(ex.pos, ex.order, code(digits[t - 1]), shape[0], shape[1], shape[2]);
                    if (has(ten, id)) {
                        hit++;
                    }
                    if (groupHit(ten, id)) {
                        grp++;
                    }
                }
                sb.append(String.format(Locale.ROOT, "/%d:%d直%d组", eval, hit, grp));
            }
            sb.append('\n');
        }
        sb.append("头名邻号十个");
        for (int eval : new int[]{30, 50, 80, 200}) {
            int hit = 0;
            int from = n - eval;
            for (int t = from; t < n; t++) {
                ExpertView ex = expert(Arrays.copyOf(digits, t), pl3);
                int id = code(digits[t]);
                int[] ten = neighborDigits(ex.pos, code(digits[t - 1]));
                if (has(ten, id)) {
                    hit++;
                }
            }
            sb.append(String.format(Locale.ROOT, "/%d:%d", eval, hit));
        }
        sb.append('\n');
    }

    private static int[] boxTen(double[][] pos, int[] order, int ban, int k0, int k1, int k2) {
        return boxTen(pos, order, ban, k0, k1, k2, 10);
    }

    private static int[] boxTen(double[][] pos, int[] order, int ban, int k0, int k1, int k2, int limit) {
        int cap = Math.max(1, limit);
        int[] a = topK(pos[0], k0);
        int[] b = topK(pos[1], k1);
        int[] c = topK(pos[2], k2);
        int m = k0 * k1 * k2;
        int[] combos = new int[m];
        double[] sc = new double[m];
        int n = 0;
        for (int i = 0; i < k0; i++) {
            for (int j = 0; j < k1; j++) {
                for (int u = 0; u < k2; u++) {
                    int id = a[i] * 100 + b[j] * 10 + c[u];
                    combos[n] = id;
                    sc[n] = pos[0][a[i]] + pos[1][b[j]] + pos[2][c[u]];
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[m];
        for (int i = 0; i < m; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (x, y) -> {
            int cmp = Double.compare(sc[y], sc[x]);
            return cmp != 0 ? cmp : Integer.compare(combos[x], combos[y]);
        });
        int[] out = new int[cap];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i : ix) {
            int id = combos[i];
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
            if (f == cap) {
                return out;
            }
        }
        for (int id : order) {
            if (f == cap) {
                break;
            }
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
        }
        return Arrays.copyOf(out, f);
    }

    /** 每位取分最高的数字，十位和个位再加左右邻号，凑满 10 注。 */
    private static int[] neighborDigits(double[][] pos, int ban) {
        int[] best = new int[3];
        for (int p = 0; p < 3; p++) {
            best[p] = topK(pos[p], 1)[0];
        }
        int[] tens = digitSpan(best[1]);
        int[] ones = digitSpan(best[2]);
        double[][] fake = new double[3][10];
        for (int p = 0; p < 3; p++) {
            System.arraycopy(pos[p], 0, fake[p], 0, 10);
        }
        int[] a = {best[0]};
        return boxFrom(a, tens, ones, fake, ban);
    }

    private static int[] digitSpan(int d) {
        int[] raw = {d, d - 1, d + 1, d - 2, d + 2};
        int[] out = new int[5];
        boolean[] used = new boolean[10];
        int f = 0;
        for (int x : raw) {
            if (x < 0 || x > 9 || used[x]) {
                continue;
            }
            used[x] = true;
            out[f++] = x;
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] boxFrom(int[] a, int[] b, int[] c, double[][] pos, int ban) {
        double[][] score = new double[3][10];
        for (int p = 0; p < 3; p++) {
            System.arraycopy(pos[p], 0, score[p], 0, 10);
        }
        int k0 = a.length;
        int k1 = b.length;
        int k2 = c.length;
        int m = k0 * k1 * k2;
        int[] combos = new int[m];
        double[] sc = new double[m];
        int n = 0;
        for (int i = 0; i < k0; i++) {
            for (int j = 0; j < k1; j++) {
                for (int u = 0; u < k2; u++) {
                    combos[n] = a[i] * 100 + b[j] * 10 + c[u];
                    sc[n] = score[0][a[i]] + score[1][b[j]] + score[2][c[u]];
                    n++;
                }
            }
        }
        Integer[] ix = new Integer[m];
        for (int i = 0; i < m; i++) {
            ix[i] = i;
        }
        Arrays.sort(ix, (x, y) -> {
            int cmp = Double.compare(sc[y], sc[x]);
            return cmp != 0 ? cmp : Integer.compare(combos[x], combos[y]);
        });
        int[] out = new int[10];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i : ix) {
            int id = combos[i];
            if (id == ban || used[id]) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
            if (f == 10) {
                break;
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 百位较准、十位个位差得远时，用定位复式把 10 注铺在十位和个位上。 */
    private static int[] neighByRank(int[] order, int seed, int ban, boolean[] used, int limit) {
        int[] out = new int[Math.max(0, limit)];
        int f = 0;
        if (limit <= 0) {
            return out;
        }
        for (int id : order) {
            if (id == ban || used[id] || hamming(id, seed) != 1) {
                continue;
            }
            used[id] = true;
            out[f++] = id;
            if (f == limit) {
                break;
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 针对短周期未命中的几套定位配方：热号、遗漏回补、极冷、冷号。 */
    private static void probeFixes(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        String[] names = {
                "回补8", "热20", "回补8+热20", "回补8+热20+极冷", "五码回补+1热+1冷",
                "回补12", "冷号", "冷号+回补12", "冷号+热12"
        };
        sb.append("===== ").append(name).append(" =====\n");
        for (int kind = 0; kind < names.length; kind++) {
            sb.append(names[kind]);
            for (int eval : new int[]{30, 40, 50, 60, 80, 200}) {
                int from = n - eval;
                int dw = 0;
                int dan = 0;
                int p500 = 0;
                int zx = 0;
                for (int t = from; t < n; t++) {
                    double[][] digit = new double[3][10];
                    int[][] seven = new int[3][7];
                    int[][] three = new int[3][3];
                    for (int p = 0; p < 3; p++) {
                        builtFix(digits, t, p, kind, digit[p], seven[p], three[p]);
                    }
                    boolean all7 = true;
                    boolean any3 = false;
                    for (int p = 0; p < 3; p++) {
                        int actual = digits[t][p];
                        boolean h7 = false;
                        for (int x : seven[p]) {
                            if (x == actual) {
                                h7 = true;
                                break;
                            }
                        }
                        if (!h7) {
                            all7 = false;
                        }
                        for (int x : three[p]) {
                            if (x == actual) {
                                any3 = true;
                                break;
                            }
                        }
                    }
                    if (all7) {
                        dw++;
                    }
                    if (any3) {
                        dan++;
                    }
                    int lastId = code(digits[t - 1]);
                    double[] score = new double[1000];
                    for (int a = 0; a < 10; a++) {
                        for (int b = 0; b < 10; b++) {
                            for (int c = 0; c < 10; c++) {
                                int id = a * 100 + b * 10 + c;
                                double v = digit[0][a] + digit[1][b] + digit[2][c];
                                if (a == b && b == c) {
                                    v -= 4;
                                } else if (a != b && b != c && a != c) {
                                    v += 0.12;
                                }
                                if (id == lastId) {
                                    v -= 6;
                                }
                                score[id] = v;
                            }
                        }
                    }
                    int[] order = rankOrder(score);
                    int id = code(digits[t]);
                    if (indexOf(order, id) < 500) {
                        p500++;
                    }
                    if (has(expertTen(order, lastId), id)) {
                        zx++;
                    }
                }
                sb.append(String.format(Locale.ROOT, " | %d期 七码%d 胆%d 大底%d 三码%d", eval, dw, dan, p500, zx));
            }
            sb.append('\n');
        }
    }

    private static void builtFix(int[][] d, int end, int pos, int kind, double[] score, int[] seven, int[] three) {
        double[] bell8 = bellAt(d, end, pos, 8);
        double[] bell12 = bellAt(d, end, pos, 12);
        double[] hot20 = hotZ(d, end, pos, 20);
        double[] hot12 = hotZ(d, end, pos, 12);
        int[] omit = omission(d, end, pos);
        for (int x = 0; x < 10; x++) {
            double cold = Math.min(2.0, omit[x] / 18.0);
            score[x] = switch (kind) {
                case 0 -> bell8[x];
                case 1 -> hot20[x];
                case 2 -> 3.0 * bell8[x] + hot20[x];
                case 3 -> 3.0 * bell8[x] + hot20[x] + (omit[x] >= 17 ? 2.4 : 0);
                case 4 -> 3.0 * bell8[x] + hot20[x];
                case 5 -> bell12[x];
                case 6 -> cold;
                case 7 -> 2.0 * cold + bell12[x];
                default -> 2.0 * cold + hot12[x];
            };
        }
        if (kind == 4) {
            int[] byBell = topK(bell8, 5);
            boolean[] used = new boolean[10];
            for (int i = 0; i < 5; i++) {
                seven[i] = byBell[i];
                used[byBell[i]] = true;
            }
            int hotPick = -1;
            double bestH = -1e9;
            int coldPick = -1;
            int bestOm = -1;
            for (int x = 0; x < 10; x++) {
                if (used[x]) {
                    continue;
                }
                if (hot20[x] > bestH) {
                    bestH = hot20[x];
                    hotPick = x;
                }
            }
            used[hotPick] = true;
            for (int x = 0; x < 10; x++) {
                if (used[x]) {
                    continue;
                }
                if (omit[x] > bestOm) {
                    bestOm = omit[x];
                    coldPick = x;
                }
            }
            seven[5] = hotPick;
            seven[6] = coldPick;
            int[] byMix = topK(score, 3);
            System.arraycopy(byMix, 0, three, 0, 3);
            return;
        }
        int[] s7 = topK(score, 7);
        int[] s3 = topK(score, 3);
        System.arraycopy(s7, 0, seven, 0, 7);
        System.arraycopy(s3, 0, three, 0, 3);
    }

    /** 短周期未命中：规则方向、遗漏落点、直选名次。 */
    private static void missDigest(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        sb.append("===== ").append(name).append(" 未命中 =====\n");
        for (int eval : new int[]{20, 30, 40, 50, 60, 80}) {
            int from = n - eval;
            int posN = 0;
            int posMiss = 0;
            int dw = 0;
            int dan = 0;
            int parityOn = 0;
            int parityHelp = 0;
            int parityHurt = 0;
            int sizeOn = 0;
            int sizeHelp = 0;
            int sizeHurt = 0;
            int primeOn = 0;
            int primeHelp = 0;
            int primeHurt = 0;
            int killHurt = 0;
            int killMiss = 0;
            int[] omitMiss = new int[4];
            int[] rankBand = new int[6];
            int poolOut = 0;
            int sumFar = 0;
            int spanOff = 0;
            int tailHurt = 0;
            int spanKill = 0;
            for (int t = from; t < n; t++) {
                int[][] hist = Arrays.copyOf(digits, t);
                ExpertView ex = expert(hist, pl3);
                int id = code(digits[t]);
                int rank = indexOf(ex.order, id);
                if (rank < 0) {
                    rank = 999;
                }
                int band = rank < 10 ? 0 : rank < 30 ? 1 : rank < 100 ? 2 : rank < 250 ? 3 : rank < 500 ? 4 : 5;
                rankBand[band]++;
                if (rank >= 500) {
                    poolOut++;
                    int[] draw = digits[t];
                    int sum = draw[0] + draw[1] + draw[2];
                    int lastSum = hist[t - 1][0] + hist[t - 1][1] + hist[t - 1][2];
                    int prevSum = t >= 2 ? hist[t - 2][0] + hist[t - 2][1] + hist[t - 2][2] : lastSum;
                    int dist = Math.abs(sum - sumCenter(lastSum, prevSum));
                    if (dist > 7) {
                        sumFar++;
                    }
                    int span = spanOf(draw);
                    int lastSpan = spanOf(hist[t - 1]);
                    int spanMain = lastSpan <= 1 ? 4 : (lastSpan >= 8 ? 5 : lastSpan);
                    if (span != spanMain && Math.abs(span - spanMain) != 1) {
                        spanOff++;
                    }
                    if (t >= 2 && spanOf(hist[t - 2]) == lastSpan && span == lastSpan) {
                        spanKill++;
                    }
                    if (t >= 2 && (prevSum % 10) == (lastSum % 10) && sum % 10 == lastSum % 10) {
                        tailHurt++;
                    }
                }
                boolean all7 = true;
                boolean any3 = false;
                boolean[] kill = pl3 ? killHot(hist, t, 4, 2) : killHot(hist, t, 5, 1);
                for (int p = 0; p < 3; p++) {
                    posN++;
                    int actual = digits[t][p];
                    int[] top7 = topK(ex.pos[p], 7);
                    int[] top3 = topK(ex.pos[p], 3);
                    boolean h7 = false;
                    for (int x : top7) {
                        if (x == actual) {
                            h7 = true;
                            break;
                        }
                    }
                    if (!h7) {
                        all7 = false;
                        posMiss++;
                        int om = omission(hist, t, p)[actual];
                        int ob = om <= 3 ? 0 : om <= 9 ? 1 : om <= 16 ? 2 : 3;
                        omitMiss[ob]++;
                        if (kill[actual]) {
                            killMiss++;
                        }
                    } else {
                        for (int x : top3) {
                            if (x == actual) {
                                any3 = true;
                                break;
                            }
                        }
                    }
                    if (!h7) {
                        for (int x : top3) {
                            if (x == actual) {
                                any3 = true;
                                break;
                            }
                        }
                    }
                    if (kill[actual]) {
                        killHurt++;
                    }
                    int oddCnt = sideCount(hist, t, p, 5, true);
                    int bigCnt = sideCount(hist, t, p, 5, false);
                    int primeCnt = primeCount(hist, t, p, 5);
                    if (oddCnt >= 4 || oddCnt <= 1) {
                        parityOn++;
                        boolean wantEven = oddCnt >= 4;
                        boolean hitSide = wantEven ? (actual % 2 == 0) : (actual % 2 == 1);
                        if (hitSide) {
                            parityHelp++;
                        } else {
                            parityHurt++;
                        }
                    }
                    if (bigCnt >= 4 || bigCnt <= 1) {
                        sizeOn++;
                        boolean wantSmall = bigCnt >= 4;
                        boolean hitSide = wantSmall ? actual < 5 : actual >= 5;
                        if (hitSide) {
                            sizeHelp++;
                        } else {
                            sizeHurt++;
                        }
                    }
                    if (primeCnt >= 4 || primeCnt <= 1) {
                        primeOn++;
                        boolean wantHe = primeCnt >= 4;
                        boolean hitSide = wantHe ? !isPrime(actual) : isPrime(actual);
                        if (hitSide) {
                            primeHelp++;
                        } else {
                            primeHurt++;
                        }
                    }
                }
                if (all7) {
                    dw++;
                }
                if (any3) {
                    dan++;
                }
            }
            sb.append(String.format(Locale.ROOT,
                    "近%d 七码%d 胆%d | 定位未中%d/%d 遗漏0-3=%d 4-9=%d 10-16=%d 17+=%d 杀号打中开奖%d(其中七码未中%d)%n",
                    eval, dw, dan, posMiss, posN, omitMiss[0], omitMiss[1], omitMiss[2], omitMiss[3], killHurt, killMiss));
            sb.append(String.format(Locale.ROOT,
                    "  奇偶触发%d 对%d 错%d | 大小触发%d 对%d 错%d | 质合触发%d 对%d 错%d%n",
                    parityOn, parityHelp, parityHurt, sizeOn, sizeHelp, sizeHurt, primeOn, primeHelp, primeHurt));
            sb.append(String.format(Locale.ROOT,
                    "  直选名次 1-10=%d 11-30=%d 31-100=%d 101-250=%d 251-500=%d 500+=%d | 大底未中%d 其中和值偏离%d 跨度偏离%d 杀跨%d 杀和尾%d%n",
                    rankBand[0], rankBand[1], rankBand[2], rankBand[3], rankBand[4], rankBand[5],
                    poolOut, sumFar, spanOff, spanKill, tailHurt));
        }
    }

    /** 每位用更短窗口里命中最高的定位模型，窗口长度逐个试。 */
    private static void shortSearch(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        sb.append("===== ").append(name).append(" 短窗模型 =====\n");
        int[] evals = {30, 50, 80, 200};
        sb.append("静态七码");
        for (DigitMode mode : DigitMode.values()) {
            sb.append(' ').append(mode);
            for (int eval : evals) {
                int hit = 0;
                int from = n - eval;
                for (int t = from; t < n; t++) {
                    boolean all = true;
                    for (int p = 0; p < 3; p++) {
                        if (!posHit(modeScore(mode, digits, t, p), digits[t][p], 7)) {
                            all = false;
                            break;
                        }
                    }
                    if (all) {
                        hit++;
                    }
                }
                sb.append(String.format(Locale.ROOT, "/%d:%d", eval, hit));
            }
            sb.append('\n');
        }
        for (int w : new int[]{16, 24, 30, 40, 50, 60, 80}) {
            int[] lens = {40, 50, 60, 80, 200};
            sb.append(String.format(Locale.ROOT, "走前W=%d", w));
            for (int eval : lens) {
                int dw = 0;
                int dan = 0;
                int p500 = 0;
                int p250 = 0;
                int zx = 0;
                int from = n - eval;
                for (int t = from; t < n; t++) {
                    double[][] digit = new double[3][10];
                    boolean all7 = true;
                    boolean any3 = false;
                    for (int p = 0; p < 3; p++) {
                        DigitMode mode = pickMode(digits, t, p, w, 7, pl3);
                        digit[p] = modeScore(mode, digits, t, p);
                        if (!posHit(digit[p], digits[t][p], 7)) {
                            all7 = false;
                        }
                        if (posHit(digit[p], digits[t][p], 3)) {
                            any3 = true;
                        }
                    }
                    if (all7) {
                        dw++;
                    }
                    if (any3) {
                        dan++;
                    }
                    int lastId = code(digits[t - 1]);
                    double[] score = new double[1000];
                    for (int a = 0; a < 10; a++) {
                        for (int b = 0; b < 10; b++) {
                            for (int c = 0; c < 10; c++) {
                                int id = a * 100 + b * 10 + c;
                                double v = digit[0][a] + digit[1][b] + digit[2][c];
                                if (a == b && b == c) {
                                    v -= 4;
                                } else if (a != b && b != c && a != c) {
                                    v += 0.12;
                                }
                                if (id == lastId) {
                                    v -= 6;
                                }
                                score[id] = v;
                            }
                        }
                    }
                    int[] order = rankOrder(score);
                    int id = code(digits[t]);
                    if (indexOf(order, id) < 500) {
                        p500++;
                    }
                    if (indexOf(order, id) < 250) {
                        p250++;
                    }
                    if (has(expertTen(order, lastId), id)) {
                        zx++;
                    }
                }
                sb.append(String.format(Locale.ROOT, " | %d期 七码%d 胆%d 大底%d 250=%d 三码%d",
                        eval, dw, dan, p500, p250, zx));
            }
            sb.append('\n');
        }
    }

    private static void walkLate(String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 12);
        int z = 0;
        int g = 0;
        int tz = 0;
        int tg = 0;
        StringBuilder marks = new StringBuilder();
        StringBuilder tmarks = new StringBuilder();
        for (int t = from; t < n; t++) {
            int[][] prefix = Arrays.copyOf(digits, t);
            int id = code(digits[t]);
            int[] bets = sanma(prefix, pl3);
            boolean direct = has(bets, id);
            boolean group = groupHit(bets, id);
            if (direct) {
                z++;
            }
            if (group) {
                g++;
            }
            marks.append(direct ? " 直" : group ? " 组" : " 失").append(String.format(Locale.ROOT, "%03d", id));
            int[] tbets = parseIds(trendCsv(prefix, prefix.length, pl3));
            boolean tdirect = has(tbets, id);
            boolean tgroup = groupHit(tbets, id);
            if (tdirect) {
                tz++;
            }
            if (tgroup) {
                tg++;
            }
            tmarks.append(tdirect ? " 直" : tgroup ? " 组" : " 失").append(String.format(Locale.ROOT, "%03d", id));
        }
        System.out.println(name + " 短周期近12 " + z + "直" + g + "组" + marks);
        System.out.println(name + " 短周期下一期 " + csv(sanma(digits, pl3)));
        System.out.println(describe(pl3));
        System.out.println(name + " 大趋势近12 " + tz + "直" + tg + "组" + tmarks);
        System.out.println(name + " 大趋势下一期 " + trendCsv(digits, digits.length, pl3));
        System.out.println(trendNote(pl3));
    }

    public static void main(String[] args) throws Exception {
        boolean localOnly = false;
        boolean short30 = false;
        if (args != null) {
            for (String arg : args) {
                if ("local".equals(arg)) {
                    localOnly = true;
                } else if ("short30".equals(arg)) {
                    short30 = true;
                }
            }
        }
        int[][] sd = loadGame(true, localOnly);
        int[][] pl = loadGame(false, localOnly);
        if (short30) {
            System.out.println("福彩3D下一期 " + csv(sanma(sd, false)));
            System.out.println(sdCoverNote);
            System.out.println("排列三下一期 " + csv(sanma(pl, true)));
            System.out.println(plCoverNote);
            return;
        }
        if (args != null && args.length > 0 && "latewalk".equals(args[0])) {
            walkLate("福彩3D", sd, false);
            walkLate("排列三", pl, true);
            return;
        }
        if (args != null && args.length > 0 && ("algos".equals(args[0]) || "near".equals(args[0]))) {
            if ("near".equals(args[0])) {
                blendLog = true;
                Blend sdBlend = blendAt(sd, sd.length, false);
                System.out.println("福彩3D 调整后 " + sdBlend.note);
                System.out.println("福彩3D 下一期 " + csv(sdBlend.bets));
                Blend plBlend = blendAt(pl, pl.length, true);
                System.out.println("排列三 调整后 " + plBlend.note);
                System.out.println("排列三 下一期 " + csv(plBlend.bets));
                return;
            }
            printAlgos("福彩3D", sd);
            printAlgos("排列三", pl);
            return;
        }
        if (args != null && args.length > 0 && "regen50".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            regenFiftyHistory(sb, "福彩3D", false, "reports/3d_asc.txt", "D:/彩票/3D对比.xlsx", "3D比对结果");
            regenFiftyHistory(sb, "排列三", true, "reports/pl3_asc.txt", "D:/彩票/排列三对比.xlsx", "排列三比对结果");
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "keep500".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            regenTrend(sb, "福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
            regenTrend(sb, "排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
            extendSanma(sb, "福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "3D比对结果");
            extendSanma(sb, "排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "排列三比对结果");
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "coverfile".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            regenCover(sb, "福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "3D比对结果");
            regenCover(sb, "排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "排列三比对结果");
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "regen".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("按最终算法重写历史。福彩3D后5注动态调整，排列三后5注按热号和值。组选含直选。\n");
            regenSanma(sb, "福彩3D 三码", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "3D比对结果");
            regenSanma(sb, "排列三 三码", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "排列三比对结果");
            regenTrend(sb, "福彩3D 大趋势", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
            regenTrend(sb, "排列三 大趋势", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
            Path out = Path.of("reports/rule_hits.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "dynrule".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("在已换上的新规则上加动态调整。后5注按近30期直选切换。直选不减少才写回。\n");
            applyDynamicSanma(sb, "福彩3D 三码", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "3D比对结果");
            applyDynamicSanma(sb, "排列三 三码", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "排列三比对结果");
            applyDynamicTrend(sb, "福彩3D 大趋势", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
            applyDynamicTrend(sb, "排列三 大趋势", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
            Path out = Path.of("reports/rule_hits.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "sdtrend".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            adoptTrend(sb, "福彩3D 大趋势", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "hits".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("完全新规则对原来的15注。组选含直选。直选更多就换，直选相同再看组选。\n");
            adoptSanma(sb, "福彩3D 三码", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "3D比对结果",
                    new String[]{"D:/彩票/3D对比.15注前.xlsx", "D:/彩票/3D对比.sanma-bak.xlsx", "D:/彩票/3D对比.xlsx.bak"});
            adoptSanma(sb, "排列三 三码", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "排列三比对结果",
                    new String[]{"D:/彩票/排列三对比.15注前.xlsx", "D:/彩票/排列三对比.sanma-bak.xlsx", "D:/彩票/排列三对比.xlsx.bak"});
            adoptTrend(sb, "福彩3D 大趋势", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
            adoptTrend(sb, "排列三 大趋势", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
            Path out = Path.of("reports/rule_hits.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "issue20".equals(args[0])) {
            replaySanma();
            rewriteTrendIssued("福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
            rewriteTrendIssued("排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
            return;
        }
        if (args != null && args.length > 0 && "dyn".equals(args[0])) {
            loadTrend("D:/彩票/3D大趋势.txt", false);
            loadTrend("D:/彩票/排列三大趋势.txt", true);
            StringBuilder sb = new StringBuilder();
            sb.append("核心15注保持不动。只比较额外5注。直选含在组选里。新增直选是15注没中、20注中的期。\n");
            probeDyn(sb, "福彩3D 三码", sd, false, highRule(false));
            probeDyn(sb, "排列三 三码", pl, true, highRule(true));
            probeDyn(sb, "福彩3D 大趋势", sd, false, trendRule(false));
            probeDyn(sb, "排列三 大趋势", pl, true, trendRule(true));
            Path out = Path.of("reports/sanma_dyn20.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "lift10".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("近10期走期。先出本期票，再试上期偏差和上期开奖邻域。直选更高才留下。\n");
            liftScan(sb, "福彩3D", sd, false);
            liftScan(sb, "排列三", pl, true);
            boostScan(sb, "福彩3D", sd, false);
            boostScan(sb, "排列三", pl, true);
            edgeScan(sb, "福彩3D", sd, false);
            edgeScan(sb, "排列三", pl, true);
            cutScan(sb, "福彩3D", sd, false);
            cutScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_lift10.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "dir".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("直选单独计，组选不含直选。看最近30、再往前30、最近100。\n");
            directProbe(sb, "福彩3D", sd, false);
            directProbe(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_direct.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "zoom".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            zoomGame(sb, "福彩3D", sd, false);
            zoomGame(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_zoom.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "now".equals(args[0])) {
            System.out.println(csv(sanma(sd, false)));
            System.out.println(describe(false));
            System.out.println(csv(sanma(pl, true)));
            System.out.println(describe(true));
            return;
        }
        if (args != null && args.length > 0 && "trend200".equals(args[0])) {
            computeTrend(sd, false);
            computeTrend(pl, true);
            StringBuilder sb = new StringBuilder();
            sb.append("大趋势三码 15 注。窗口 200 期，直选多的留下，直选相同再留直选+组选。\n");
            sb.append("福彩3D ").append(trendNote(false)).append('\n');
            sb.append("下期 ").append(trendCsv(sd, sd.length, false)).append('\n');
            sb.append(marksN(sd, Math.max(40, sd.length - 30), sd.length, false, trendRule(false), TREND_OUT)).append('\n');
            sb.append("排列三 ").append(trendNote(true)).append('\n');
            sb.append("下期 ").append(trendCsv(pl, pl.length, true)).append('\n');
            sb.append(marksN(pl, Math.max(40, pl.length - 30), pl.length, true, trendRule(true), TREND_OUT)).append('\n');
            Path out = Path.of("reports/sanma_trend200.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "widen".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("15注。窗口改成10、30、40、60、100，仍按近100期直选、再按直选+组选留下。前100期核对。\n");
            spanScan(sb, "福彩3D", sd, false);
            spanScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_widen.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "peek".equals(args[0])) {
            peekRules(sd, false);
            peekRules(pl, true);
            return;
        }
        if (args != null && args.length > 0 && "mix30".equals(args[0])) {
            mix30(sd, false);
            mix30(pl, true);
            return;
        }
        if (args != null && args.length > 0 && "w30".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("15注，数据窗口固定30期。近30期直选多的留下，直选相同再留直选+组选。再往前100期核对。\n");
            w30Scan(sb, "福彩3D", sd, false);
            w30Scan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_w30.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "replay3".equals(args[0])) {
            replaySanma();
            return;
        }
        if (args != null && args.length > 0 && "replaytrend".equals(args[0])) {
            replayTrend();
            return;
        }
        if (args != null && args.length > 0 && "replay".equals(args[0])) {
            replayStored();
            return;
        }
        if (args != null && args.length > 0 && "hits".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("15注。直选多的留下，直选相同再留直选+组选。近100期选规则，再往前100期核对。\n");
            sb.append("组选次数含直选。相邻两期重合达到75%，或15注里有12注及以上相同，就不留。\n");
            hitScan(sb, "福彩3D", sd, false);
            hitScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_hits.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "c15".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码15注。近20期窗口里，最新一期直选、组选优先，再看近5期，然后这20期。前20期只作对照。\n");
            sb.append("组选次数含直选。相邻两期重合达到75%，或15注里有12注及以上相同，就不留。\n");
            cut15Scan(sb, "福彩3D", sd, false);
            cut15Scan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_c15.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "c10".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码收到10注。按最近30期的直选、再按组选留下。前30期只作对照。\n");
            sb.append("组选次数含直选。前30期只作对照。\n");
            cut10Scan(sb, "福彩3D", sd, false);
            cut10Scan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_c10.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "late".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("最近几期三码直选没中。近30期直选至少4，前30期直选至少2，重合低于75%，相邻两期不能有16注相同。\n");
            sb.append("在这些条件里，优先补上最近8期的直选。组选次数含直选。\n");
            lateScan(sb, "福彩3D", sd, false);
            lateScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_late.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "today".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("最新开奖组选直选都未中。热号继续贴上期，冷号改为按遗漏分取，再和现行比最近30期。\n");
            sb.append("直选至少4。相邻两期有16注及以上相同就不留。组选次数含直选。\n");
            todayScan(sb, "福彩3D", sd, false);
            todayScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_today.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "jump".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("最新开奖跳开上期。20注里留一部分离上期至少差两位的号，再和现行比最近30期。\n");
            jumpScan(sb, "福彩3D", sd, false);
            jumpScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_jump.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "w30".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码按30期窗口走期。直选至少4，组选尽量多。相邻两期有15注及以上相同就视为太黏，不留。\n");
            sb.append("组选次数含直选。重合是相邻两期相同号码的平均占比。\n");
            window30Scan(sb, "福彩3D", sd, false);
            window30Scan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_w30.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "ten".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码只回测最近10期，走期直选。不做按位加减。目标10期至少3直。\n");
            tenReport(sb, "福彩3D", sd, false);
            tenReport(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_ten.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "last".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("只看上一期预测和开奖号做纠偏，给出下一期20注。\n");
            lastFix(sb, "福彩3D", sd, false, 993);
            lastFix(sb, "排列三", pl, true, 446);
            Path out = Path.of("reports/sanma_last.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "gap30".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("最近30期，预测号离开奖号的差。只看这30期。\n");
            gap30(sb, "福彩3D", sd, false);
            gap30(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_gap30.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "near".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码只回看最近30期来决定要不要补顺序、补哪一位。3D和排三分开。\n");
            sb.append("原平移一直留在候选里。补了顺序或单位置±1却没有更高的直选、组选，就维持原票。\n");
            nearReport(sb, "福彩3D", sd, false);
            nearReport(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_near30.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "rep".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码与上一期预测相同的号码，看这些重复号是否直选或组选命中。\n");
            repeatScan(sb, "福彩3D", sd, false);
            repeatScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_repeat.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "dash".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("组六平移之上，热组多留顺序。留几组、留几个顺序按最近窗口直选现算，平移也按同一窗口重算。\n");
            sb.append("热组0留2序就是现在的每组一个顺序。前100是再往前100期。\n");
            int[][] sdLocal = parseXlsx(Path.of("D:/彩票/3D.xlsx"));
            int[][] plLocal = parseXlsx(Path.of("D:/彩票/排列三.xlsx"));
            sb.append("3D期数=").append(sdLocal.length).append(" 排三期数=").append(plLocal.length).append('\n');
            mixScan(sb, "福彩3D", sdLocal, false);
            modeScan(sb, "福彩3D", sdLocal, false);
            mixScan(sb, "排列三", plLocal, true);
            modeScan(sb, "排列三", plLocal, true);
            Path out = Path.of("reports/sanma_dasheng.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "trend".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码窗口按最近走势重扫。窗口内越近的期权重越大。\n");
            sb.append("排序：近30直选、近30组选、近20直选、近20组选、近10直选、近10组选，再看近50。前50只作对照。\n");
            trendScan(sb, "福彩3D", sd, false);
            trendScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_trend.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "wscan".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("窗口10到100，每位±1环移，整组20注一起平移。按近50期直选、其次组选、再看近200期直选留窗口。\n");
            windowScan(sb, "福彩3D", sd, false);
            windowScan(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_window.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "adj".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码20注按窗口里的百十个差值做固定平移。差值每期重算，不写死。\n");
            sb.append("近50是最近50期，前50是再往前50期。目标近50直选5、组选10。\n");
            shiftSearch(sb, "福彩3D", sd, false);
            shiftSearch(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_shift.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "g20".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("20注按组选号。目标近50期直选5、组选10。随机20注直选约1次，20个组六约6次组选。\n");
            sb.append("前50是再往前的50期，用来看是不是只贴住最近50期。\n");
            groupSearch(sb, "福彩3D", sd, false);
            groupSearch(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_group20.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "box2".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码定位复式换底。直选基线：30期0.3 50期0.5 80期0.8 200期2。\n");
            boxModels(sb, "福彩3D", sd, false);
            boxModels(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_box.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "gap".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("三码10注与开奖号的差。直选基线1%，组选约看同号不同序。\n");
            sanmaGap(sb, "福彩3D", sd, false);
            sanmaGap(sb, "排列三", pl, true);
            boxProbe(sb, "福彩3D", sd, false);
            boxProbe(sb, "排列三", pl, true);
            Path out = Path.of("reports/sanma_gap.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "fix".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("专项配方。七码基线34.3% 胆65.7% 大底50% 三码1%。\n");
            probeFixes(sb, "福彩3D", sd, false);
            probeFixes(sb, "排列三", pl, true);
            Path out = Path.of("reports/short_fix.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        if (args != null && args.length > 0 && "miss".equals(args[0])) {
            StringBuilder sb = new StringBuilder();
            sb.append("短周期未命中与窗口试算。七码全中基线34.3%，胆码≥1位65.7%，大底500=50%，三码10注=1%。\n\n");
            missDigest(sb, "福彩3D", sd, false);
            shortSearch(sb, "福彩3D", sd, false);
            missDigest(sb, "排列三", pl, true);
            shortSearch(sb, "排列三", pl, true);
            Path out = Path.of("reports/short_miss.txt");
            Files.createDirectories(out.getParent());
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
            System.out.println(sb);
            return;
        }
        StringBuilder sb = new StringBuilder();
        boolean fast = args != null && args.length > 0 && "expert".equals(args[0]);
        sb.append("1000注直选打分对照。基线：三码20注直选2%  大底500=50%  250注=25%  七码全中34.3%  胆码≥1位65.7%\n");
        sb.append("h2 是后一半，用来锁定；前一半只参与稳健分 min(前,后)。\n\n");
        if (!fast) {
            diagnose(sd, "福彩3D", sb);
            runGame("福彩3D", sd, sb);
            sb.append('\n');
            diagnose(pl, "排列三", sb);
            runGame("排列三", pl, sb);
        }
        sb.append("\n===== 生产锁定（对外接口）=====\n");
        sb.append("3D=").append(describe(false)).append("  排三=").append(describe(true)).append('\n');
        reportLocked(sb, "福彩3D", sd, false);
        reportLocked(sb, "排列三", pl, true);
        Path out = Path.of("reports/flow1000_tune.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        System.out.println(sb);
    }

    /** 最近 30 期，平移结果离开奖号有多近。 */
    private static void gap30(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(41, n - 30);
        int[] kind = new int[4];
        int[] pos = new int[3];
        int[] signPos = new int[3];
        int[] signNeg = new int[3];
        int wrapGap = 0;
        int lineGap = 0;
        int zx = 0;
        int grp = 0;
        int orderZx = 0;
        int orderGrp = 0;
        int nudgeZx = 0;
        int nudgeGrp = 0;
        sb.append("===== ").append(name).append(" =====\n");
        for (int t = from; t < n; t++) {
            int[][] hist = Arrays.copyOf(digits, t);
            int[] bets = legacyShiftSanma(hist, pl3);
            int id = code(digits[t]);
            int[] base = base20(hist, hist.length, pl3);
            int[] off = fitShift(hist, hist.length, pl3, pl3 ? plWindow : sdWindow, 1, true);
            int[] withOrder = shapeTickets(base, off, true, -1);
            int[] withNudge = shapeTickets(base, off, false, pl3 ? 2 : 0);
            if (has(withOrder, id)) {
                orderZx++;
            }
            if (groupHit(withOrder, id)) {
                orderGrp++;
            }
            if (has(withNudge, id)) {
                nudgeZx++;
            }
            if (groupHit(withNudge, id)) {
                nudgeGrp++;
            }
            if (has(bets, id)) {
                zx++;
                kind[0]++;
                continue;
            }
            if (groupHit(bets, id)) {
                grp++;
                kind[1]++;
                sb.append(String.format(Locale.ROOT, "顺序 %03d%n", id));
                continue;
            }
            int close = closestBet(bets, id);
            int[] diff = posDiff(close, id);
            int nz = 0;
            int at = -1;
            for (int p = 0; p < 3; p++) {
                if (diff[p] != 0) {
                    nz++;
                    at = p;
                }
            }
            int ad = at < 0 ? 0 : Math.abs(diff[at]);
            int circ = at < 0 ? 0 : Math.min(ad, 10 - ad);
            if (nz == 1 && circ == 1) {
                kind[2]++;
                pos[at]++;
                if (diff[at] > 0) {
                    signPos[at]++;
                } else {
                    signNeg[at]++;
                }
                if (ad == 9) {
                    wrapGap++;
                } else {
                    lineGap++;
                }
                sb.append(String.format(Locale.ROOT, "差1 %03d 近%03d %s%+d%n",
                        id, close, at == 0 ? "百" : at == 1 ? "十" : "个", diff[at]));
            } else {
                kind[3]++;
                sb.append(String.format(Locale.ROOT, "较远 %03d 近%03d 位差%d%n", id, close, nz));
            }
        }
        sb.append(String.format(Locale.ROOT,
                "直选%d 只差顺序%d 单位置差1 %d 较远%d | 百%d 十%d 个%d | + %d/%d/%d - %d/%d/%d | 环差%d 直差%d%n",
                kind[0], kind[1], kind[2], kind[3], pos[0], pos[1], pos[2],
                signPos[0], signPos[1], signPos[2], signNeg[0], signNeg[1], signNeg[2], wrapGap, lineGap));
        sb.append(String.format(Locale.ROOT, "平移命中 %d直 %d组%n", zx, grp + zx));
        sb.append(String.format(Locale.ROOT, "同平移再留前4组第二序 %d直 %d组 | 同平移再补%s位±1 %d直 %d组%n",
                orderZx, orderGrp, pl3 ? "个" : "百", nudgeZx, nudgeGrp));
    }

    private static int closestBet(int[] bets, int id) {
        int best = bets.length == 0 ? -1 : bets[0];
        int bestNz = 9;
        int bestAbs = 99;
        for (int bet : bets) {
            int[] diff = posDiff(bet, id);
            int nz = 0;
            int abs = 0;
            for (int p = 0; p < 3; p++) {
                if (diff[p] != 0) {
                    nz++;
                    abs += Math.min(Math.abs(diff[p]), 10 - Math.abs(diff[p]));
                }
            }
            if (nz < bestNz || (nz == bestNz && abs < bestAbs)) {
                bestNz = nz;
                bestAbs = abs;
                best = bet;
            }
        }
        return best;
    }

    /** 开奖减预测。差 9 或 -9 留着，用来区分 0/9 是不是环上的差 1。 */
    private static int[] posDiff(int bet, int id) {
        return new int[]{
                id / 100 - bet / 100,
                (id / 10) % 10 - (bet / 10) % 10,
                id % 10 - bet % 10
        };
    }

    /** 几种上期偏差用法，只看近10期走期直选。 */
    private static void liftScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(41, n - TEN_LOOK);
        TenRule rule = highRule(pl3);
        String[] labels = {
                "只出本期",
                "现行：远号也整组跟偏差",
                "只处理同号不同序和单位置差1",
                "只单位置差1",
                "只补第二序",
                "半留本期半跟偏差",
                "远号只动差最大的那一位",
                "近号按原序不算调序"
        };
        sb.append("===== ").append(name).append(" =====\n");
        int bestZ = -1;
        int bestG = -1;
        int bestKind = 0;
        for (int kind = 0; kind < labels.length; kind++) {
            int z = 0;
            int g = 0;
            StringBuilder hits = new StringBuilder();
            for (int t = from; t < n; t++) {
                int[] bets = liftTickets(digits, t, pl3, rule, kind);
                int id = code(digits[t]);
                if (has(bets, id)) {
                    z++;
                    hits.append(String.format(Locale.ROOT, " 直%03d", id));
                } else if (groupHit(bets, id)) {
                    g++;
                    hits.append(String.format(Locale.ROOT, " 组%03d", id));
                } else {
                    hits.append(String.format(Locale.ROOT, " 失%03d", id));
                }
            }
            sb.append(String.format(Locale.ROOT, "%d直%d组 %s%s%n", z, z + g > 0 ? g + z : g, labels[kind], hits));
            if (z > bestZ || (z == bestZ && g > bestG)) {
                bestZ = z;
                bestG = g;
                bestKind = kind;
            }
        }
        sb.append("留下 ").append(labels[bestKind]).append(String.format(Locale.ROOT, " %d直%n", bestZ));
    }

    /** 不搬上期整组偏差，改用上期开奖邻域换尾巴，或两套规则拼接。 */
    private static void boostScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(41, n - TEN_LOOK);
        TenRule rule = highRule(pl3);
        TenRule other = pl3 ? new TenRule(4, 5, 4, 2, 3) : new TenRule(2, 15, 2, 2, 5, 1, 1);
        String[] labels = {
                "只出本期",
                "尾4换上期邻域",
                "尾6换上期邻域",
                "尾8换上期邻域",
                "头4上期邻域",
                "尾4换上期原号另序",
                "跟号12+热位8",
                "跟号10+热位10",
                "热位12+跟号8",
                "尾4换近号"
        };
        sb.append("===== ").append(name).append(" 拔高 =====\n");
        int bestZ = -1;
        int bestKind = 0;
        for (int kind = 0; kind < labels.length; kind++) {
            int z = 0;
            int g = 0;
            StringBuilder hits = new StringBuilder();
            for (int t = from; t < n; t++) {
                int[] bets = boostKind(digits, t, pl3, rule, other, kind);
                int id = code(digits[t]);
                if (has(bets, id)) {
                    z++;
                    hits.append(String.format(Locale.ROOT, " 直%03d", id));
                } else if (groupHit(bets, id)) {
                    g++;
                    hits.append(String.format(Locale.ROOT, " 组%03d", id));
                } else {
                    hits.append(String.format(Locale.ROOT, " 失%03d", id));
                }
            }
            sb.append(String.format(Locale.ROOT, "%d直%d组 %s%s%n", z, z + g, labels[kind], hits));
            if (z > bestZ) {
                bestZ = z;
                bestKind = kind;
            }
        }
        sb.append("留下 ").append(labels[bestKind]).append(String.format(Locale.ROOT, " %d直%n", bestZ));
    }

    private static int[] boostKind(int[][] digits, int end, boolean pl3, TenRule rule, TenRule other, int kind) {
        int[] now = tenTickets(digits, end, pl3, rule);
        int[] alt = tenTickets(digits, end, pl3, other);
        int last = end >= 1 ? code(digits[end - 1]) : -1;
        int[] neigh = last < 0 ? new int[0] : lastNeigh(last);
        int[] perms = last < 0 ? new int[0] : recentOne(last);
        int[] recent = recentCodes(digits, end, 8, false);
        return switch (kind) {
            case 1 -> takeFill(now, neigh, 16);
            case 2 -> takeFill(now, neigh, 14);
            case 3 -> takeFill(now, neigh, 12);
            case 4 -> takeFill(neigh, now, Math.min(4, neigh.length));
            case 5 -> takeFill(now, perms, 16);
            case 6 -> takeFill(pl3 ? alt : now, pl3 ? now : alt, 12);
            case 7 -> takeFill(pl3 ? alt : now, pl3 ? now : alt, 10);
            case 8 -> takeFill(pl3 ? now : alt, pl3 ? alt : now, 12);
            case 9 -> takeFill(now, recent, 16);
            default -> now;
        };
    }

    private static int[] recentOne(int id) {
        int[] out = new int[6];
        boolean[] used = new boolean[1000];
        int f = addPerms(out, used, 0, id);
        return Arrays.copyOf(out, f);
    }

    /** 4x2x3 有 24 格只留 20，换截取方式看能否多中。 */
    private static void cutScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - TEN_LOOK);
        TenRule rule = highRule(pl3);
        String[] labels = {"现行嵌套截 20", "格子分最高 20", "离上期最近 20", "同上期同位数最多 20"};
        sb.append("===== ").append(name).append(" 截取 =====\n");
        int bestZ = -1;
        int bestKind = 0;
        for (int kind = 0; kind < labels.length; kind++) {
            int z = 0;
            int g = 0;
            StringBuilder hits = new StringBuilder();
            for (int t = from; t < n; t++) {
                int[] bets = cutTickets(digits, t, pl3, rule, kind);
                int id = code(digits[t]);
                if (has(bets, id)) {
                    z++;
                    hits.append(String.format(Locale.ROOT, " 直%03d", id));
                } else if (groupHit(bets, id)) {
                    g++;
                    hits.append(String.format(Locale.ROOT, " 组%03d", id));
                } else {
                    hits.append(String.format(Locale.ROOT, " 失%03d", id));
                }
            }
            sb.append(String.format(Locale.ROOT, "%d直%d组 %s%s%n", z, z + g, labels[kind], hits));
            if (z > bestZ) {
                bestZ = z;
                bestKind = kind;
            }
        }
        sb.append("留下 ").append(labels[bestKind]).append(String.format(Locale.ROOT, " %d直%n", bestZ));
    }

    private static int[] cutTickets(int[][] digits, int end, boolean pl3, TenRule rule, int kind) {
        if (kind == 0) {
            return tenTickets(digits, end, pl3, rule);
        }
        double[][] pos = boxPos(digits, end, rule);
        int last = end >= 1 ? code(digits[end - 1]) : 0;
        int[] raw = boxPick(pos, new int[]{rule.a, rule.b, rule.c}, last, kind);
        if (rule.pos < 0) {
            return raw;
        }
        int[] off = {0, 0, 0};
        off[rule.pos] = rule.delta;
        return applyShift(raw, off[0], off[1], off[2], true, false);
    }

    private static double[][] boxPos(int[][] digits, int end, TenRule rule) {
        if (rule.kind == 4) {
            double[][][] trans = new double[3][10][10];
            int from = Math.max(1, end - rule.window);
            int len = end - from;
            for (int i = 0; i < len; i++) {
                double wgt = rule.decay >= 0.999 ? 1.0 : Math.pow(rule.decay, len - 1 - i);
                int t = from + i;
                for (int p = 0; p < 3; p++) {
                    trans[p][digits[t - 1][p]][digits[t][p]] += wgt;
                }
            }
            double[][] pos = new double[3][10];
            if (end > 0) {
                for (int p = 0; p < 3; p++) {
                    int prev = digits[end - 1][p];
                    for (int x = 0; x < 10; x++) {
                        pos[p][x] = trans[p][prev][x];
                    }
                }
            }
            return pos;
        }
        double[][] pos = new double[3][10];
        if (rule.kind == 3) {
            for (int p = 0; p < 3; p++) {
                int[] om = omission(digits, end, p);
                for (int x = 0; x < 10; x++) {
                    pos[p][x] = om[x];
                }
            }
        } else {
            int from = Math.max(0, end - rule.window);
            int len = end - from;
            for (int i = 0; i < len; i++) {
                double wgt = rule.decay >= 0.999 ? 1.0 : Math.pow(rule.decay, len - 1 - i);
                int t = from + i;
                for (int p = 0; p < 3; p++) {
                    pos[p][digits[t][p]] += wgt;
                }
            }
        }
        return pos;
    }

    private static int[] boxPick(double[][] pos, int[] take, int last, int kind) {
        int[] a = topK(pos[0], take[0]);
        int[] b = topK(pos[1], take[1]);
        int[] c = topK(pos[2], take[2]);
        int nAll = take[0] * take[1] * take[2];
        int[] all = new int[nAll];
        double[] score = new double[nAll];
        int n = 0;
        for (int x : a) {
            for (int y : b) {
                for (int z : c) {
                    int id = x * 100 + y * 10 + z;
                    all[n] = id;
                    if (kind == 1) {
                        score[n] = pos[0][x] + pos[1][y] + pos[2][z];
                    } else if (kind == 2) {
                        int[] d = posDiff(id, last);
                        score[n] = -(Math.abs(d[0]) + Math.abs(d[1]) + Math.abs(d[2]));
                    } else {
                        int same = (x == last / 100 ? 1 : 0)
                                + (y == (last / 10) % 10 ? 1 : 0)
                                + (z == last % 10 ? 1 : 0);
                        score[n] = same;
                    }
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int cmp = Double.compare(score[j], score[i]);
            return cmp != 0 ? cmp : Integer.compare(all[i], all[j]);
        });
        int[] out = new int[Math.min(20, n)];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < n && f < 20; i++) {
            f = addPlain(out, used, f, all[ord[i]]);
        }
        return Arrays.copyOf(out, f);
    }

    /** 在近10期上细扫跟号/热位窗口和格子，直选高于现行才报。 */
    private static void edgeScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - TEN_LOOK);
        TenRule locked = highRule(pl3);
        scoreWindow(digits, from, n, pl3, locked);
        TenRule best = locked;
        int[] kinds = {2, 3, 4};
        int[] windows = {3, 4, 5, 6, 7, 8, 9, 10, 12, 15, 18, 20};
        for (int kind : kinds) {
            for (int w : windows) {
                for (int a = 1; a <= 8; a++) {
                    for (int b = 1; b <= 8; b++) {
                        for (int c = 1; c <= 8; c++) {
                            int prod = a * b * c;
                            if (prod < 8 || prod > 36) {
                                continue;
                            }
                            TenRule rule = new TenRule(kind, w, a, b, c);
                            scoreWindow(digits, from, n, pl3, rule);
                            if (rule.zx > best.zx || (rule.zx == best.zx && rule.grp > best.grp && rule.zx >= locked.zx)) {
                                if (rule.zx > locked.zx || (rule.zx == locked.zx && rule.grp > locked.grp)) {
                                    best = rule;
                                }
                            }
                        }
                    }
                }
            }
        }
        sb.append("===== ").append(name).append(" 格子细扫 =====\n");
        sb.append("现行 ").append(locked.text()).append('\n');
        if (best.zx > locked.zx) {
            sb.append("更高 ").append(best.text()).append('\n');
        } else {
            sb.append("没有格子比现行更多直选\n");
        }
    }

    private static int[] liftTickets(int[][] digits, int end, boolean pl3, TenRule rule, int kind) {
        int[] now = tenTickets(digits, end, pl3, rule);
        if (kind == 0 || end < 41) {
            return now;
        }
        int[] lastPred = tenTickets(digits, end - 1, pl3, rule);
        int draw = code(digits[end - 1]);
        DailyFix fix;
        if (kind == 7) {
            fix = classifyMissRaw(lastPred, draw);
        } else {
            fix = classifyMiss(lastPred, draw);
        }
        if (kind == 2) {
            if (!fix.extraOrder && !(Math.abs(fix.dh) + Math.abs(fix.dt) + Math.abs(fix.du) == 1)) {
                return now;
            }
            if (Math.abs(fix.dh) + Math.abs(fix.dt) + Math.abs(fix.du) > 1) {
                return applyLastBias(now, new DailyFix(fix.extraOrder, 0, 0, 0, fix.text));
            }
        }
        if (kind == 3) {
            int n1 = Math.abs(fix.dh) + Math.abs(fix.dt) + Math.abs(fix.du);
            if (n1 != 1) {
                return now;
            }
            return applyLastBias(now, new DailyFix(false, fix.dh, fix.dt, fix.du, fix.text));
        }
        if (kind == 4) {
            if (!fix.extraOrder) {
                return now;
            }
            return applyLastBias(now, new DailyFix(true, 0, 0, 0, fix.text));
        }
        if (kind == 5) {
            return applyShift(now, fix.dh, fix.dt, fix.du, true, true);
        }
        if (kind == 6) {
            int axes = (fix.dh != 0 ? 1 : 0) + (fix.dt != 0 ? 1 : 0) + (fix.du != 0 ? 1 : 0);
            if (axes <= 1) {
                return applyLastBias(now, fix);
            }
            int pos = 0;
            int mag = Math.abs(fix.dh);
            if (Math.abs(fix.dt) > mag) {
                pos = 1;
                mag = Math.abs(fix.dt);
            }
            if (Math.abs(fix.du) > mag) {
                pos = 2;
            }
            int[] off = {0, 0, 0};
            off[pos] = pos == 0 ? fix.dh : pos == 1 ? fix.dt : fix.du;
            return applyLastBias(now, new DailyFix(false, off[0], off[1], off[2], fix.text));
        }
        return applyLastBias(now, fix);
    }

    /** 偏差按原顺序最近的一注算，不先调序。 */
    private static DailyFix classifyMissRaw(int[] bets, int draw) {
        if (has(bets, draw)) {
            return DailyFix.none();
        }
        if (groupHit(bets, draw)) {
            return new DailyFix(true, 0, 0, 0, "上期同号不同序，补第二序");
        }
        int close = closestBet(bets, draw);
        int[] w = wrapDiff(close, draw);
        int nz = 0;
        for (int p = 0; p < 3; p++) {
            if (w[p] != 0) {
                nz++;
            }
        }
        int dh = clamp1(w[0]);
        int dt = clamp1(w[1]);
        int du = clamp1(w[2]);
        if (nz == 1 && Math.abs(w[0]) + Math.abs(w[1]) + Math.abs(w[2]) == 1) {
            String pos = dh != 0 ? "百" : dt != 0 ? "十" : "个";
            int d = dh + dt + du;
            return new DailyFix(false, dh, dt, du, "上期直选差1，" + pos + (d > 0 ? "+1" : "-1"));
        }
        return new DailyFix(false, dh, dt, du, "上期较远，按原序近号每位最多移1"
                + axisText("百", dh) + axisText("十", dt) + axisText("个", du));
    }

    private static void zoomGame(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int end = n - 1;
        int draw = code(digits[end]);
        sb.append("===== ").append(name).append(" =====\n");
        digitRank(sb, digits, end, draw);
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        List<TenRule> rules = new ArrayList<>();
        rules.add(highRule(pl3));
        if (pl3) {
            rules.add(coldNear(2, 6, 2, 1, 6));
            rules.add(coldNear(2, 6, 2, 0.92, 6));
            rules.add(coldNear(2, 5, 2, 1, 6));
            rules.add(coldNear(2, 5, 2, 0.92, 6));
            rules.add(coldNear(2, 4, 3, 1, 6));
            TenRule wide = new TenRule(9, 30, 2, 2, 8, 2, -1);
            wide.decay = 0.92;
            wide.cut = 8;
            wide.keep = 10;
            rules.add(wide);
        } else {
            for (int[] sh : new int[][]{{10, 3, 2}, {8, 4, 2}, {10, 2, 2}, {9, 3, 2}, {8, 3, 3}, {10, 4, 1}}) {
                for (int cut : new int[]{2, 8}) {
                    TenRule rule = new TenRule(9, 30, sh[0], sh[1], sh[2]);
                    rule.cut = cut;
                    rule.keep = cut == 8 ? 10 : 0;
                    rules.add(rule);
                    TenRule shifted = new TenRule(9, 30, sh[0], sh[1], sh[2], 1, -1);
                    shifted.cut = cut;
                    shifted.keep = cut == 8 ? 10 : 0;
                    rules.add(shifted);
                }
            }
        }
        for (TenRule rule : rules) {
            Hit30 hit = scoreLook(digits, from, n, pl3, rule);
            int[] pg = countLook(digits, priorFrom, from, pl3, rule);
            sb.append(String.format(Locale.ROOT, "重合%.0f%% 黏连%d 前30 %d直%d组 最新%s %s%n",
                    hit.overlap() * 100, hit.sticky, pg[0], pg[1], lastWord(hit.last), rule.text()));
            sb.append("  逐期").append(marks(digits, from, n, pl3, rule)).append('\n');
            sb.append("  下一期 ").append(csv(tenTickets(digits, n, pl3, rule))).append('\n');
        }
        sleeveProbe(sb, digits, pl3);
    }

    /** 现行 20 注保留前若干注，尾部换成冷号或跳号，看直选会不会掉。 */
    private static void sleeveProbe(StringBuilder sb, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int[][] shapes = pl3
                ? new int[][]{{6, 2, 4}, {2, 6, 2}, {4, 3, 3}}
                : new int[][]{{7, 3, 2}, {8, 3, 3}, {5, 4, 4}};
        sb.append("---- 尾部换冷号或跳号 ----\n");
        for (int[] sh : shapes) {
            for (int mode = 0; mode < 2; mode++) {
                for (int keep : new int[]{12, 14, 16, 18}) {
                    int z = 0;
                    int g = 0;
                    int share = 0;
                    int pairs = 0;
                    int sticky = 0;
                    int last = 0;
                    int[] prev = null;
                    for (int t = from; t < n; t++) {
                        int[] bets = sleeve(digits, t, pl3, sh, mode, keep);
                        int id = code(digits[t]);
                        if (has(bets, id)) {
                            z++;
                            if (t == n - 1) {
                                last = 2;
                            }
                        } else if (t == n - 1 && groupHit(bets, id)) {
                            last = 1;
                        }
                        if (groupHit(bets, id)) {
                            g++;
                        }
                        if (prev != null) {
                            int s = intersect(prev, bets);
                            share += s;
                            pairs++;
                            if (s >= 16) {
                                sticky++;
                            }
                        }
                        prev = bets;
                    }
                    if (z < 4) {
                        continue;
                    }
                    double overlap = pairs == 0 ? 1 : share / (20.0 * pairs);
                    sb.append(String.format(Locale.ROOT,
                            "留%d %s %dx%dx%d 重合%.0f%% 黏连%d %d直%d组 最新%s%n",
                            keep, mode == 0 ? "冷分" : "热跳", sh[0], sh[1], sh[2],
                            overlap * 100, sticky, z, g, lastWord(last)));
                }
            }
        }
    }

    private static int[] sleeve(int[][] digits, int end, boolean pl3, int[] sh, int mode, int keepHead) {
        int[] head = tenTickets(digits, end, pl3, highRule(pl3));
        TenRule extra = new TenRule(mode == 0 ? 3 : 2, 30, sh[0], sh[1], sh[2]);
        extra.cut = mode == 0 ? 1 : 6;
        int last = end > 0 ? code(digits[end - 1]) : 0;
        int[] tail = mode == 0
                ? tenBox(digits, end, extra)
                : farFirst(boxPos(digits, end, extra), new int[]{sh[0], sh[1], sh[2]}, last);
        return takeFill(head, tail, keepHead);
    }

    private static TenRule coldNear(int a, int b, int c, double decay, int fresh) {
        TenRule rule = new TenRule(3, 30, a, b, c, 2, -1);
        rule.decay = decay;
        rule.cut = 2;
        rule.fresh = fresh;
        return rule;
    }

    /** 开奖前，这一注三位在热号和遗漏里分别排第几。1 是最热或最冷。 */
    private static void digitRank(StringBuilder sb, int[][] digits, int end, int draw) {
        int[] digs = {draw / 100, (draw / 10) % 10, draw % 10};
        String[] posName = {"百", "十", "个"};
        TenRule hot = new TenRule(2, 30, 1, 1, 1);
        TenRule cold = new TenRule(3, 30, 1, 1, 1);
        double[][] hotPos = boxPos(digits, end, hot);
        double[][] coldPos = boxPos(digits, end, cold);
        for (int p = 0; p < 3; p++) {
            sb.append(String.format(Locale.ROOT, "%s%d 热第%d 冷第%d  ",
                    posName[p], digs[p], rankOf(hotPos[p], digs[p]), rankOf(coldPos[p], digs[p])));
        }
        sb.append('\n');
    }

    private static int rankOf(double[] score, int digit) {
        int rank = 1;
        for (int i = 0; i < score.length; i++) {
            if (score[i] > score[digit]) {
                rank++;
            }
        }
        return rank;
    }

    /** 热号贴上期、冷号按遗漏。只留下直选不低于现行、组选更高，或直选更高的规则。 */
    private static void todayScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append("最近开奖");
        for (int t = Math.max(0, n - 6); t < n; t++) {
            sb.append(String.format(Locale.ROOT, " %03d", code(digits[t])));
        }
        sb.append('\n');
        Hit30 current = scoreLook(digits, from, n, pl3, highRule(pl3));
        int lastId = code(digits[n - 1]);
        sb.append(String.format(Locale.ROOT, "现行 重合%.0f%% 黏连%d/%d %s 最新%s%03d%n",
                current.overlap() * 100, current.sticky, current.pairs, current.rule.text(),
                lastWord(current.last), lastId));
        sb.append("现行逐期").append(marks(digits, from, n, pl3, current.rule)).append('\n');
        sb.append("上期票 ").append(csv(tenTickets(digits, n - 1, pl3, highRule(pl3)))).append('\n');
        explainMiss(sb, digits, n - 1, pl3, highRule(pl3), lastId);
        List<TenRule> bases = todayBases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> better = new ArrayList<>();
        List<Hit30> caught = new ArrayList<>();
        Hit30 bestAny = null;
        for (TenRule baseRule : bases) {
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCache(digits, times, cache, rule);
                        if (bestAny == null || hitBetter(hit, bestAny)) {
                            bestAny = hit;
                        }
                        if (hit.zx < 4 || hit.overlap() >= 0.75 || hit.sticky > 0) {
                            continue;
                        }
                        if (hit.zx > current.zx || (hit.zx == current.zx && hit.grp > current.grp)) {
                            keepBest(better, hit, 10);
                        } else if (hit.last > 0 && current.last == 0 && hit.zx >= current.zx
                                && hit.grp >= current.grp - 1) {
                            keepBest(caught, hit, 6);
                        }
                    }
                }
            }
        }
        sb.append("基规则 ").append(bases.size()).append('\n');
        if (bestAny != null) {
            sb.append(String.format(Locale.ROOT, "扫描最高 重合%.0f%% 黏连%d 最新%s %s%n",
                    bestAny.overlap() * 100, bestAny.sticky, lastWord(bestAny.last), bestAny.rule.text()));
        }
        if (better.isEmpty()) {
            sb.append("没有规则在30期里超过现行的直选或组选。\n");
        } else {
            sb.append("---- 高于现行 ----\n");
            for (Hit30 hit : better) {
                if (priorFrom < from) {
                    int[] pg = countLook(digits, priorFrom, from, pl3, hit.rule);
                    hit.priorZ = pg[0];
                    hit.priorG = pg[1];
                }
                sb.append(String.format(Locale.ROOT, "重合%.0f%% 黏连%d 前30 %d直%d组 最新%s %s%n",
                        hit.overlap() * 100, hit.sticky, hit.priorZ, hit.priorG, lastWord(hit.last), hit.rule.text()));
            }
        }
        if (!caught.isEmpty()) {
            sb.append("---- 30期不差、最新一期命中 ----\n");
            for (Hit30 hit : caught) {
                sb.append(String.format(Locale.ROOT, "重合%.0f%% 最新%s %s%n",
                        hit.overlap() * 100, lastWord(hit.last), hit.rule.text()));
            }
        }
        sb.append("现行下一期 ").append(csv(tenTickets(digits, n, pl3, highRule(pl3)))).append('\n');
    }

    /**
     * 最近 8 期直选连着没中时，换一条仍能守住近 30 期的规则。
     * 前 30 期直选不到 2 的不留，避免只贴住眼前这几期。
     */
    private static void lateScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        sb.append("===== ").append(name).append(" =====\n");
        Hit30 current = scoreLook(digits, from, n, pl3, highRule(pl3));
        int[] priorNow = countLook(digits, priorFrom, from, pl3, current.rule);
        sb.append(String.format(Locale.ROOT, "现行 近30 %d直%d组 近8直%d 前30 %d直%d组 重合%.0f%% %s%n",
                current.zx, current.grp, current.tail, priorNow[0], priorNow[1],
                current.overlap() * 100, current.rule.text()));
        sb.append("近12").append(marks(digits, Math.max(from, n - 12), n, pl3, current.rule)).append('\n');
        List<TenRule> bases = todayBases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> kept = new ArrayList<>();
        for (TenRule baseRule : bases) {
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCache(digits, times, cache, rule);
                        if (hit.zx < 4 || hit.overlap() >= 0.75 || hit.sticky > 0) {
                            continue;
                        }
                        if (hit.tail <= current.tail && hit.zx <= current.zx && hit.grp <= current.grp) {
                            continue;
                        }
                        kept.add(hit);
                    }
                }
            }
        }
        kept.sort(Flow1000Ranker::lateOrder);
        sb.append("候选 ").append(kept.size()).append('\n');
        Hit30 lock = null;
        int shown = 0;
        int checked = 0;
        for (Hit30 hit : kept) {
            if (checked >= 40 && lock != null) {
                break;
            }
            int[] prior = countLook(digits, priorFrom, from, pl3, hit.rule);
            hit.priorZ = prior[0];
            hit.priorG = prior[1];
            checked++;
            if (shown < 8) {
                sb.append(String.format(Locale.ROOT, "近8直%d 近30 %d直%d组 前30 %d直%d组 重合%.0f%% %s%n",
                        hit.tail, hit.zx, hit.grp, hit.priorZ, hit.priorG, hit.overlap() * 100, hit.rule.text()));
                shown++;
            }
            boolean tailUp = hit.tail > current.tail && hit.zx >= current.zx;
            boolean windowUp = hit.zx > current.zx || (hit.zx == current.zx && hit.grp > current.grp);
            if (lock == null && hit.priorZ >= 1 && (tailUp || windowUp)) {
                lock = hit;
            }
        }
        if (lock == null) {
            sb.append("没有规则能在补上近8期的同时守住前30期。现行保持不变。\n");
            return;
        }
        sb.append("留下 ").append(lock.rule.text()).append('\n');
        sb.append("留下近12").append(marks(digits, Math.max(from, n - 12), n, pl3, lock.rule)).append('\n');
        sb.append(String.format(Locale.ROOT,
                "LOCK kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d keep=%d tail=%d zx=%d grp=%d priorZ=%d%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut, lock.rule.keep,
                lock.tail, lock.zx, lock.grp, lock.priorZ));
    }


    private static final int SANMA_OUT = 15;
    private static final int SANMA_LOOK = 20;
    /** 近20期里，这几期的直选、组选排在整窗前面。 */
    private static final int SANMA_RECENT = 5;

    private static final class TrendCache {
        int n;
        int tail;
        TenRule rule;
        String note;
        List<TrendDraw> draws = new ArrayList<>();
    }

    private static final class TrendDraw {
        String qh = "";
        String bets = "";
        String realHm = "";
    }

    private static final class TrendBoard {
        int len;
        int[] draw;
        int[] prev;
        double[][][] hot1;
        double[][][] hotD;
        double[][][] cold;
        int[][][] ordH1;
        int[][][] ordHD;
        int[][][] ordC;
        final int[] ids = new int[20];
        final double[] scores = new double[20];
        final int[] idsB = new int[20];
        final double[] scoresB = new double[20];
        final int[] merged = new int[15];
        final boolean[] used = new boolean[1000];
        final int[] touched = new int[48];
        int touchedN;
    }

    private static int oneDigit(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        char ch = s.trim().charAt(0);
        return ch >= '0' && ch <= '9' ? ch - '0' : 0;
    }

    private static TenRule trendRule(boolean pl3) {
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        return cache == null ? null : cache.rule;
    }

    /**
     * 15 注、近 200 期。先把格子快扫进短名单，再用和线上同一套出票把短名单的平移、尾部邻号重打分。
     * 直选多的留下；直选相同再留直选+组选。组选含直选。
     */
    private static TrendCache pickTrend(int[][] digits, boolean pl3) {
        long t0 = System.currentTimeMillis();
        String name = pl3 ? "排列三" : "福彩3D";
        int n = digits.length;
        int from = Math.max(40, n - TREND_LOOK);
        TrendBoard board = buildTrendBoard(digits, from, n);
        List<TenRule> bases = trendBases();
        System.out.println(name + " 大趋势基规则 " + bases.size() + " 窗口 " + board.len);
        List<Hit30> top = new ArrayList<>();
        List<Hit30> coldTop = new ArrayList<>();
        List<Hit30> mixTop = new ArrayList<>();
        int bi = 0;
        for (TenRule base : bases) {
            if ((bi++ % 800) == 0) {
                System.out.println(name + " 快扫 " + bi + "/" + bases.size());
            }
            int[] zg = scoreTrendFast(board, base);
            Hit30 worst = top.size() < 45 ? null : top.get(top.size() - 1);
            if (hitRateBetter(zg[0], zg[1], worst)) {
                keepTrend(top, trendHit(base, zg[0], zg[1]), 45);
            }
            if (base.kind == 3) {
                Hit30 coldWorst = coldTop.size() < 8 ? null : coldTop.get(coldTop.size() - 1);
                if (hitRateBetter(zg[0], zg[1], coldWorst)) {
                    keepTrend(coldTop, trendHit(base, zg[0], zg[1]), 8);
                }
            } else if (base.kind == 9) {
                Hit30 mixWorst = mixTop.size() < 10 ? null : mixTop.get(mixTop.size() - 1);
                if (hitRateBetter(zg[0], zg[1], mixWorst)) {
                    keepTrend(mixTop, trendHit(base, zg[0], zg[1]), 10);
                }
            }
        }
        System.out.println(name + " 快扫完成 " + (System.currentTimeMillis() - t0) + "ms，开始精确打分");
        List<TenRule> seeds = new ArrayList<>();
        addTrendSeeds(seeds, top);
        addTrendSeeds(seeds, coldTop);
        addTrendSeeds(seeds, mixTop);
        seeds.add(retarget(highRule(pl3), TREND_LOOK));
        addTrendChamps(seeds, pl3);
        Hit30 best = null;
        int exact = 0;
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (TenRule seed : seeds) {
            List<TenRule> family = new ArrayList<>();
            family.add(seed);
            if (seed.kind == 2 || seed.kind == 9) {
                TenRule second = new TenRule(9, TREND_LOOK, seed.a, seed.b, seed.c);
                second.decay = seed.decay;
                second.cut = 12;
                second.keep = seed.keep > 0 ? seed.keep : 10;
                family.add(second);
            }
            for (TenRule baseRule : family) {
                int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 6};
                for (int fresh : freshSet) {
                    for (int pos = -1; pos <= 2; pos++) {
                        int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                        for (int delta : deltas) {
                            TenRule rule = copyRule(baseRule, pos, delta, fresh);
                            String key = trendKey(rule);
                            if (!seen.add(key)) {
                                continue;
                            }
                            exact++;
                            Hit30 hit = scoreTrendExact(digits, from, board, rule);
                            if (best == null || trendBetter(hit, best)) {
                                best = hit;
                            }
                        }
                    }
                }
            }
            if (exact > 0 && exact % 80 == 0) {
                System.out.println(name + " 精确 " + exact + " 当前 " + best.zx + "直" + best.grp + "组");
            }
        }
        if (best == null) {
            TenRule rule = retarget(highRule(pl3), TREND_LOOK);
            best = scoreTrendExact(digits, from, board, rule);
        }
        int checkAt = n - 1;
        int[] viaTen = clipTo(tenTickets(digits, checkAt, pl3, best.rule), TREND_OUT);
        int[] viaCache = clipTo(compose(digits, checkAt, trendBase(
                best.rule.kind == 3 || best.rule.decay >= 0.999
                        ? trendHot(digits, checkAt, 1) : trendHot(digits, checkAt, best.rule.decay),
                trendCold(digits, checkAt), best.rule, code(digits[checkAt - 1])), best.rule), TREND_OUT);
        if (!Arrays.equals(viaTen, viaCache)) {
            System.out.println(name + " 大趋势出票不一致 " + csv(viaTen) + " / " + csv(viaCache));
        }
        TrendCache picked = new TrendCache();
        picked.rule = best.rule;
        picked.note = "近" + board.len + "期 " + best.zx + "个直选，" + best.grp + "个直选+组选 " + trendBody(best.rule);
        System.out.println(name + " 大趋势留下 " + picked.note
                + " 精确" + exact + " 耗时" + (System.currentTimeMillis() - t0) + "ms");
        return picked;
    }

    /** 已经在 200 期上验过的规则。新搜索命中不超过它们时，仍留原来的。 */
    private static void addTrendChamps(List<TenRule> seeds, boolean pl3) {
        if (pl3) {
            TenRule wide = new TenRule(9, TREND_LOOK, 3, 3, 2, 2, -1);
            wide.decay = 0.92;
            wide.cut = 12;
            wide.keep = 8;
            seeds.add(wide);
            TenRule moved = new TenRule(9, TREND_LOOK, 3, 5, 4, 1, 1);
            moved.cut = 2;
            moved.fresh = 6;
            seeds.add(moved);
            TenRule hit = new TenRule(9, TREND_LOOK, 6, 5, 2, 2, 1);
            hit.decay = 0.92;
            hit.cut = 8;
            hit.keep = 8;
            seeds.add(hit);
            return;
        }
        TenRule hot = new TenRule(2, TREND_LOOK, 8, 2, 4, 2, 1);
        hot.cut = 2;
        seeds.add(hot);
        TenRule wide = new TenRule(2, TREND_LOOK, 4, 2, 4, 2, 1);
        wide.cut = 2;
        wide.fresh = 6;
        seeds.add(wide);
    }

    private static void addTrendSeeds(List<TenRule> seeds, List<Hit30> top) {
        for (Hit30 hit : top) {
            seeds.add(hit.rule);
        }
    }

    private static Hit30 trendHit(TenRule rule, int zx, int grp) {
        Hit30 hit = new Hit30();
        hit.rule = rule;
        hit.zx = zx;
        hit.grp = grp;
        hit.slots = TREND_OUT;
        return hit;
    }

    /** 直选多的更好；直选相同再比直选+组选。组选含直选。 */
    private static boolean hitRateBetter(int zx, int grp, Hit30 other) {
        if (other == null) {
            return true;
        }
        if (zx != other.zx) {
            return zx > other.zx;
        }
        return grp > other.grp;
    }

    private static boolean trendBetter(Hit30 a, Hit30 b) {
        if (a.zx != b.zx) {
            return a.zx > b.zx;
        }
        if (a.grp != b.grp) {
            return a.grp > b.grp;
        }
        return a.overlap() < b.overlap();
    }

    private static void keepTrend(List<Hit30> top, Hit30 hit, int limit) {
        int i = 0;
        while (i < top.size() && trendBetter(top.get(i), hit)) {
            i++;
        }
        top.add(i, hit);
        if (top.size() > limit) {
            top.remove(top.size() - 1);
        }
    }

    private static String trendKey(TenRule rule) {
        return rule.kind + ":" + rule.window + ":" + rule.a + ":" + rule.b + ":" + rule.c
                + ":" + rule.decay + ":" + rule.cut + ":" + rule.keep
                + ":" + rule.pos + ":" + rule.delta + ":" + rule.fresh;
    }

    private static TenRule retarget(TenRule src, int window) {
        TenRule rule = new TenRule(src.kind, window, src.a, src.b, src.c, src.pos, src.delta);
        rule.decay = src.decay;
        rule.fresh = src.fresh;
        rule.cut = src.cut;
        rule.keep = src.keep;
        return rule;
    }

    private static String trendBody(TenRule rule) {
        String body = switch (rule.kind) {
            case 2 -> "热位" + rule.window + " " + rule.a + "x" + rule.b + "x" + rule.c;
            case 3 -> "冷位" + rule.window + " " + rule.a + "x" + rule.b + "x" + rule.c;
            case 9 -> "热冷各半" + rule.window + " " + rule.a + "x" + rule.b + "x" + rule.c;
            default -> "规则" + rule.kind;
        };
        if (rule.decay < 0.999) {
            body += String.format(Locale.ROOT, " 衰减%.2f", rule.decay);
        }
        if (rule.cut == 1) {
            body += " 高分";
        } else if (rule.cut == 2) {
            body += " 近上期";
        } else if (rule.cut == 6) {
            body += " 跳号优先";
        } else if (rule.cut == 8) {
            body += " 热近冷分" + (rule.keep > 0 ? rule.keep : 10);
        } else if (rule.cut == 12) {
            body += " 热近冷二序" + (rule.keep > 0 ? rule.keep : 10);
        }
        if (rule.pos >= 0) {
            body += (rule.pos == 0 ? " 百" : rule.pos == 1 ? " 十" : " 个") + (rule.delta > 0 ? "+1" : "-1");
        }
        if (rule.fresh > 0) {
            body += " 尾" + rule.fresh + "上期邻域";
        }
        return body;
    }

    private static TrendBoard buildTrendBoard(int[][] digits, int from, int end) {
        int len = Math.max(0, end - from);
        TrendBoard board = new TrendBoard();
        board.len = len;
        board.draw = new int[len];
        board.prev = new int[len];
        board.hot1 = new double[len][][];
        board.hotD = new double[len][][];
        board.cold = new double[len][][];
        board.ordH1 = new int[len][3][10];
        board.ordHD = new int[len][3][10];
        board.ordC = new int[len][3][10];
        for (int i = 0; i < len; i++) {
            int t = from + i;
            board.draw[i] = code(digits[t]);
            board.prev[i] = t > 0 ? code(digits[t - 1]) : 0;
            board.hot1[i] = trendHot(digits, t, 1);
            board.hotD[i] = trendHot(digits, t, 0.92);
            board.cold[i] = trendCold(digits, t);
            for (int p = 0; p < 3; p++) {
                orderDigits(board.hot1[i][p], board.ordH1[i][p]);
                orderDigits(board.hotD[i][p], board.ordHD[i][p]);
                orderDigits(board.cold[i][p], board.ordC[i][p]);
            }
        }
        return board;
    }

    private static double[][] trendHot(int[][] digits, int end, double decay) {
        double[][] pos = new double[3][10];
        int from = Math.max(0, end - TREND_LOOK);
        int len = end - from;
        for (int i = 0; i < len; i++) {
            double wgt = decay >= 0.999 ? 1.0 : Math.pow(decay, len - 1 - i);
            int t = from + i;
            for (int p = 0; p < 3; p++) {
                pos[p][digits[t][p]] += wgt;
            }
        }
        return pos;
    }

    private static double[][] trendCold(int[][] digits, int end) {
        double[][] pos = new double[3][10];
        for (int p = 0; p < 3; p++) {
            int[] om = omission(digits, end, p);
            for (int x = 0; x < 10; x++) {
                pos[p][x] = om[x];
            }
        }
        return pos;
    }

    private static void orderDigits(double[] s, int[] order) {
        for (int i = 0; i < 10; i++) {
            order[i] = i;
        }
        for (int i = 1; i < 10; i++) {
            int v = order[i];
            double sv = s[v];
            int j = i;
            while (j > 0) {
                int u = order[j - 1];
                double su = s[u];
                if (su > sv || (su == sv && u < v)) {
                    break;
                }
                order[j] = u;
                j--;
            }
            order[j] = v;
        }
    }

    /** 和 tenTickets 同一套出票，位置分用已经算好的 200 期窗口。 */
    private static Hit30 scoreTrendExact(int[][] digits, int from, TrendBoard board, TenRule rule) {
        Hit30 hit = new Hit30();
        hit.rule = rule;
        hit.slots = TREND_OUT;
        int[] prevBets = null;
        int stickyAt = Math.max(8, (TREND_OUT * 4) / 5);
        double[][][] hotAll = rule.kind == 3 ? board.cold : (rule.decay < 0.999 ? board.hotD : board.hot1);
        for (int i = 0; i < board.len; i++) {
            int[] base = trendBase(hotAll[i], board.cold[i], rule, board.prev[i]);
            int[] bets = clipTo(compose(digits, from + i, base, rule), TREND_OUT);
            int id = board.draw[i];
            boolean direct = has(bets, id);
            if (direct) {
                hit.zx++;
            }
            if (groupHit(bets, id)) {
                hit.grp++;
            }
            if (prevBets != null) {
                int share = intersect(prevBets, bets);
                hit.share += share;
                hit.pairs++;
                if (share >= stickyAt) {
                    hit.sticky++;
                }
            }
            prevBets = bets;
        }
        rule.zx = hit.zx;
        rule.grp = hit.grp;
        return hit;
    }

    private static int[] trendBase(double[][] hot, double[][] cold, TenRule rule, int last) {
        int[] take = {Math.min(10, rule.a), Math.min(10, rule.b), Math.min(10, rule.c)};
        if (rule.kind == 9) {
            int keepHot = rule.keep > 0 ? rule.keep : 10;
            int hotCut = (rule.cut == 8 || rule.cut == 12) ? 2 : rule.cut;
            int coldCut = (rule.cut == 8 || rule.cut == 12) ? 1 : rule.cut;
            int[] hotBets = pickCut(hot, take, last, hotCut);
            int[] coldBets = rule.cut == 12 ? scoreAndSecond(cold, take) : pickCut(cold, take, last, coldCut);
            return takeFill(hotBets, coldBets, keepHot);
        }
        double[][] pos = rule.kind == 3 ? cold : hot;
        return pickCut(pos, take, last, rule.cut);
    }

    private static int[] pickCut(double[][] pos, int[] take, int last, int cut) {
        if (cut == 6) {
            return farFirst(pos, take, last);
        }
        if (cut <= 0) {
            return boxCross(pos, take);
        }
        return boxPick(pos, take, last, cut);
    }

    private static int[] scoreTrendFast(TrendBoard board, TenRule rule) {
        boolean coldRule = rule.kind == 3;
        int[][][] ord = coldRule ? board.ordC : (rule.decay < 0.999 ? board.ordHD : board.ordH1);
        double[][][] pos = coldRule ? board.cold : (rule.decay < 0.999 ? board.hotD : board.hot1);
        int[][][] ordCold = board.ordC;
        double[][][] posCold = board.cold;
        int aN = Math.min(10, Math.max(1, rule.a));
        int bN = Math.min(10, Math.max(1, rule.b));
        int cN = Math.min(10, Math.max(1, rule.c));
        int zx = 0;
        int grp = 0;
        int[][] kept = new int[board.len][];
        for (int i = 0; i < board.len; i++) {
            int n;
            if (rule.kind == 9) {
                int hotCut = (rule.cut == 8 || rule.cut == 12) ? 2 : rule.cut;
                int coldCut = (rule.cut == 8 || rule.cut == 12) ? 1 : rule.cut;
                int keep = rule.keep > 0 ? rule.keep : 10;
                int hotN = fillBox(ord[i], pos[i], aN, bN, cN, board.prev[i], hotCut, board.ids, board.scores);
                int coldN = fillBox(ordCold[i], posCold[i], aN, bN, cN, board.prev[i], coldCut, board.idsB, board.scoresB);
                n = merge15(board, board.ids, hotN, board.idsB, coldN, keep);
            } else {
                int got = fillBox(ord[i], pos[i], aN, bN, cN, board.prev[i], rule.cut, board.ids, board.scores);
                n = Math.min(TREND_OUT, got);
                System.arraycopy(board.ids, 0, board.merged, 0, n);
            }
            kept[i] = Arrays.copyOf(board.merged, n);
            int id = board.draw[i];
            int g = groupKey(id);
            boolean direct = false;
            boolean group = false;
            for (int k = 0; k < n; k++) {
                if (board.merged[k] == id) {
                    direct = true;
                }
                if (groupKey(board.merged[k]) == g) {
                    group = true;
                }
            }
            if (direct) {
                zx++;
            }
            if (group) {
                grp++;
            }
        }
        int bestZ = zx;
        int bestG = grp;
        for (int slot = 0; slot < 3; slot++) {
            for (int delta = -1; delta <= 1; delta += 2) {
                int dh = slot == 0 ? delta : 0;
                int dt = slot == 1 ? delta : 0;
                int du = slot == 2 ? delta : 0;
                int sz = 0;
                int sg = 0;
                for (int i = 0; i < board.len; i++) {
                    int id = board.draw[i];
                    int g = groupKey(id);
                    boolean direct = false;
                    boolean group = false;
                    int[] row = kept[i];
                    for (int k = 0; k < row.length; k++) {
                        int sid = shiftId(row[k], dh, dt, du, true);
                        if (sid == id) {
                            direct = true;
                        }
                        if (groupKey(sid) == g) {
                            group = true;
                        }
                    }
                    if (direct) {
                        sz++;
                    }
                    if (group) {
                        sg++;
                    }
                }
                if (sz > bestZ || (sz == bestZ && sg > bestG)) {
                    bestZ = sz;
                    bestG = sg;
                }
            }
        }
        return new int[]{bestZ, bestG};
    }

    private static int fillBox(int[][] ord, double[][] pos, int aN, int bN, int cN, int last, int cut,
                               int[] ids, double[] scores) {
        int n = 0;
        int lh = last / 100;
        int lt = (last / 10) % 10;
        int lu = last % 10;
        for (int i = 0; i < aN; i++) {
            int x = ord[0][i];
            for (int j = 0; j < bN; j++) {
                int y = ord[1][j];
                for (int k = 0; k < cN; k++) {
                    int z = ord[2][k];
                    int id = x * 100 + y * 10 + z;
                    double score;
                    if (cut == 2) {
                        score = -(Math.abs(x - lh) + Math.abs(y - lt) + Math.abs(z - lu));
                    } else if (cut == 6) {
                        int ham = (x != lh ? 1 : 0) + (y != lt ? 1 : 0) + (z != lu ? 1 : 0);
                        score = (ham >= 2 ? 1000 : 0) + pos[0][x] + pos[1][y] + pos[2][z];
                    } else {
                        score = pos[0][x] + pos[1][y] + pos[2][z];
                    }
                    n = consider(ids, scores, n, 20, id, score);
                }
            }
        }
        return n;
    }

    private static int consider(int[] ids, double[] scores, int n, int limit, int id, double score) {
        int pos = 0;
        while (pos < n) {
            double s = scores[pos];
            if (score < s || (score == s && id >= ids[pos])) {
                pos++;
                continue;
            }
            break;
        }
        if (pos >= limit) {
            return n;
        }
        int end = n < limit ? n : limit - 1;
        for (int i = end; i > pos; i--) {
            ids[i] = ids[i - 1];
            scores[i] = scores[i - 1];
        }
        ids[pos] = id;
        scores[pos] = score;
        return n < limit ? n + 1 : n;
    }

    private static int merge15(TrendBoard board, int[] hot, int hotN, int[] cold, int coldN, int keep) {
        clearUsed(board);
        int f = 0;
        int n1 = Math.min(Math.max(keep, 0), hotN);
        for (int i = 0; i < n1 && f < TREND_OUT; i++) {
            f = pushBet(board, hot[i], f);
        }
        for (int i = 0; i < coldN && f < TREND_OUT; i++) {
            f = pushBet(board, cold[i], f);
        }
        for (int i = n1; i < hotN && f < TREND_OUT; i++) {
            f = pushBet(board, hot[i], f);
        }
        clearUsed(board);
        return f;
    }

    private static int pushBet(TrendBoard board, int id, int f) {
        if (id < 0 || board.used[id] || f >= TREND_OUT) {
            return f;
        }
        board.used[id] = true;
        if (board.touchedN < board.touched.length) {
            board.touched[board.touchedN++] = id;
        }
        board.merged[f] = id;
        return f + 1;
    }

    private static void clearUsed(TrendBoard board) {
        for (int i = 0; i < board.touchedN; i++) {
            board.used[board.touched[i]] = false;
        }
        board.touchedN = 0;
    }

    private static List<TenRule> trendBases() {
        List<TenRule> out = new ArrayList<>();
        int w = TREND_LOOK;
        double[] decays = {1, 0.92};
        int[] cuts = {1, 2, 6};
        // 每位至少 2 个数字。只留 1 个时，15 注的这一位会完全一样。
        for (int a = 2; a <= 8; a++) {
            for (int b = 2; b <= 8; b++) {
                for (int c = 2; c <= 8; c++) {
                    int prod = a * b * c;
                    if (prod < 15 || prod > 64) {
                        continue;
                    }
                    addTrendShape(out, w, a, b, c, decays, cuts);
                }
            }
        }
        int[][] wide = {{10, 3, 2}, {10, 2, 3}, {3, 10, 2}, {2, 10, 3}, {3, 2, 10}, {2, 3, 10}};
        for (int[] sh : wide) {
            addTrendShape(out, w, sh[0], sh[1], sh[2], decays, cuts);
        }
        return out;
    }

    private static void addTrendShape(List<TenRule> out, int w, int a, int b, int c, double[] decays, int[] cuts) {
        for (double decay : decays) {
            for (int cut : cuts) {
                TenRule hot = new TenRule(2, w, a, b, c);
                hot.decay = decay;
                hot.cut = cut;
                out.add(hot);
            }
        }
        for (int cut : cuts) {
            TenRule cold = new TenRule(3, w, a, b, c);
            cold.cut = cut;
            out.add(cold);
        }
        int[] keeps = {8, 10, 12};
        for (double decay : decays) {
            for (int cut : cuts) {
                TenRule mix = new TenRule(9, w, a, b, c);
                mix.decay = decay;
                mix.cut = cut;
                out.add(mix);
            }
            for (int keep : keeps) {
                TenRule mix = new TenRule(9, w, a, b, c);
                mix.decay = decay;
                mix.cut = 8;
                mix.keep = keep;
                out.add(mix);
            }
        }
    }

    private static int[] clipSanma(int[] bets) {
        if (bets == null || bets.length <= SANMA_OUT) {
            return bets == null ? new int[0] : bets;
        }
        return Arrays.copyOf(bets, SANMA_OUT);
    }

    /**
     * 用当前三码规则和大趋势规则，按开奖前的历史重算已保存的预测。
     * 三码写回对比表的推荐号码。大趋势写下最近 500 期，每期带上已开号码。
     */
    private static void replayStored() throws Exception {
        replayGame("福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "D:/彩票/3D大趋势.txt", "3D比对结果", true);
        replayGame("排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "D:/彩票/排列三大趋势.txt", "排列三比对结果", true);
    }

    /** 只重写大趋势最近 500 期，不动三码对比表。 */
    private static void replayTrend() {
        writeTrendHistory("福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D大趋势.txt");
        writeTrendHistory("排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三大趋势.txt");
    }

    private static void writeTrendHistory(String name, boolean pl3, String histFile, String trendFile) {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        computeTrend(digits, pl3);
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (cache == null || cache.rule == null) {
            System.out.println(name + " 大趋势没有规则");
            return;
        }
        cache.draws = new ArrayList<>();
        int from = Math.max(40, digits.length - HISTORY_KEEP);
        int trendZx = 0;
        int trendGrp = 0;
        for (int i = from; i < digits.length; i++) {
            TrendDraw draw = new TrendDraw();
            Hm hm = history.get(i);
            draw.qh = hm.getQh() == null ? "" : hm.getQh().trim();
            draw.bets = trendCsv(digits, i, pl3);
            draw.realHm = String.format(Locale.ROOT, "%03d", code(digits[i]));
            cache.draws.add(draw);
            int[] ids = parseIds(draw.bets);
            int id = code(digits[i]);
            if (hasId(ids, id)) {
                trendZx++;
            }
            if (groupHit(ids, id)) {
                trendGrp++;
            }
        }
        String extra = pl3 ? supplementName(pl3, cache.rule) : "动态调整";
        cache.note = "近" + cache.draws.size() + "期 " + extra + " " + trendZx + "直" + trendGrp + "组 "
                + trendBody(cache.rule);
        saveTrend(trendFile, pl3);
        System.out.println(name + " 大趋势写下 " + cache.draws.size() + " 期。"
                + cache.note);
        System.out.println(name + " 近12" + marksN(digits, Math.max(from, digits.length - 12), digits.length, pl3, cache.rule, TREND_OUT));
    }

    /**
     * 原来的 15 注和完全按新规则重算的 20 注比直选、组选。
     * 直选不减少、组选不减少，并且至少一项更多，才整段换成新规则。否则写回原来的 15 注。
     */
    private static void adoptSanma(StringBuilder sb, String name, boolean pl3, String histFile, String compareFile,
                                   String sheet, String[] backups) throws Exception {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        Map<String, String> oldByQh = oldRecommends(backups);
        Map<String, Integer> qhIndex = new HashMap<>();
        Map<String, Integer> realIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
            realIndex.put(padCode(hm.toString()), i);
        }
        int oldZ = 0;
        int oldG = 0;
        int newZ = 0;
        int newG = 0;
        int scored = 0;
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
            int id = codeOf(row.getRealHm());
            if (idx < 40 || id < 0) {
                continue;
            }
            String oldText = oldByQh.get(row.getQh() == null ? "" : row.getQh().trim());
            int[] oldBets = firstCore(parseIds(oldText));
            if (oldBets.length == 0) {
                oldBets = firstCore(parseIds(row.getAiRecommendHm()));
            }
            int[] fresh = issuedTickets(digits, idx, pl3, highRule(pl3));
            if (has(oldBets, id)) {
                oldZ++;
            }
            if (groupHit(oldBets, id)) {
                oldG++;
            }
            if (has(fresh, id)) {
                newZ++;
            }
            if (groupHit(fresh, id)) {
                newG++;
            }
            scored++;
        }
        boolean take = moreHits(newZ, newG, oldZ, oldG);
        int written = 0;
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
            if (idx < 40) {
                continue;
            }
            String qh = row.getQh() == null ? "" : row.getQh().trim();
            String next;
            if (take) {
                next = csv(issuedTickets(digits, idx, pl3, highRule(pl3)));
            } else {
                String oldText = oldByQh.get(qh);
                int[] oldBets = firstCore(parseIds(oldText));
                next = oldBets.length == 0 ? csv(firstCore(parseIds(row.getAiRecommendHm()))) : csv(oldBets);
            }
            if (!next.equals(row.getAiRecommendHm() == null ? "" : row.getAiRecommendHm().trim())) {
                written++;
            }
            row.setAiRecommendHm(next);
        }
        Path target = Path.of(compareFile);
        Path tmp = Path.of(compareFile + ".writing.xlsx");
        EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(rows);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        sb.append(String.format(Locale.ROOT, "%s 已开%d期 原15注 %d直%d组 | 新规则20注 %d直%d组 | %s，写回%d行%n",
                name, scored, oldZ, oldG, newZ, newG, take ? "直组增加，换成新规则" : "没有增加，仍用原15注", written));
    }

    private static void adoptTrend(StringBuilder sb, String name, boolean pl3, String histFile, String trendFile) {
        loadTrend(trendFile, pl3);
        TenRule rule = trendRule(pl3);
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (rule == null || cache == null) {
            sb.append(name).append(" 没有规则\n");
            return;
        }
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        Map<String, Integer> qhIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
        }
        int oldZ = 0;
        int oldG = 0;
        int newZ = 0;
        int newG = 0;
        int scored = 0;
        for (TrendDraw draw : cache.draws) {
            Integer idx = qhIndex.get(trimToEmpty(draw.qh));
            if (idx == null || idx < 40 || trimToEmpty(draw.realHm).isEmpty()) {
                continue;
            }
            int id = code(digits[idx]);
            int[] oldBets = firstCore(parseIds(draw.bets));
            int[] fresh = issuedTickets(digits, idx, pl3, rule);
            if (has(oldBets, id)) {
                oldZ++;
            }
            if (groupHit(oldBets, id)) {
                oldG++;
            }
            if (has(fresh, id)) {
                newZ++;
            }
            if (groupHit(fresh, id)) {
                newG++;
            }
            scored++;
        }
        boolean take = moreHits(newZ, newG, oldZ, oldG);
        for (TrendDraw draw : cache.draws) {
            Integer idx = qhIndex.get(trimToEmpty(draw.qh));
            if (idx != null && idx >= 40) {
                draw.bets = take
                        ? csv(issuedTickets(digits, idx, pl3, rule))
                        : csv(firstCore(parseIds(draw.bets)));
                continue;
            }
            if (trimToEmpty(draw.realHm).isEmpty()) {
                int[] next = take
                        ? issuedTickets(digits, digits.length, pl3, rule)
                        : clipTo(tenTickets(digits, digits.length, pl3, rule), TREND_OUT);
                draw.bets = csv(next);
            }
        }
        cache.note = String.format(Locale.ROOT, "近%d期 原15注 %d直%d组，新规则20注 %d直%d组，%s",
                scored, oldZ, oldG, newZ, newG,
                !take ? "直选没有增加，仍用原15注" : newZ > oldZ ? "直选增加，已换新规则" : "组选增加，已换新规则");
        saveTrend(trendFile, pl3);
        sb.append(String.format(Locale.ROOT, "%s %s%n", name, cache.note));
    }

    /** 直选优先。直选更多就换；直选相同再留组选更多的。组选含直选。 */
    private static boolean moreHits(int newZ, int newG, int oldZ, int oldG) {
        if (newZ != oldZ) {
            return newZ > oldZ;
        }
        return newG > oldG;
    }

    /** 动态调整相对当前新规则：直选不减少就换上。直选相同也换，因为后 5 注会跟着近期直选变。 */
    private static void applyDynamicSanma(StringBuilder sb, String name, boolean pl3, String histFile,
                                          String compareFile, String sheet) throws Exception {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        Map<String, Integer> qhIndex = new HashMap<>();
        Map<String, Integer> realIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
            realIndex.put(padCode(hm.toString()), i);
        }
        int oldZ = 0;
        int oldG = 0;
        int newZ = 0;
        int newG = 0;
        int scored = 0;
        Map<Integer, String> freshByIdx = new HashMap<>();
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
            int id = codeOf(row.getRealHm());
            if (idx < 40 || id < 0) {
                continue;
            }
            int[] oldBets = parseIds(row.getAiRecommendHm());
            int[] fresh = dynamicTickets(digits, idx, pl3, highRule(pl3));
            freshByIdx.put(idx, csv(fresh));
            if (has(oldBets, id)) {
                oldZ++;
            }
            if (groupHit(oldBets, id)) {
                oldG++;
            }
            if (has(fresh, id)) {
                newZ++;
            }
            if (groupHit(fresh, id)) {
                newG++;
            }
            scored++;
        }
        boolean take = newZ >= oldZ;
        int written = 0;
        if (take) {
            for (CompareVO row : rows) {
                if (row == null) {
                    continue;
                }
                int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
                if (idx < 40) {
                    continue;
                }
                String next = freshByIdx.get(idx);
                if (next == null) {
                    continue;
                }
                if (!next.equals(row.getAiRecommendHm() == null ? "" : row.getAiRecommendHm().trim())) {
                    written++;
                }
                row.setAiRecommendHm(next);
            }
            Path target = Path.of(compareFile);
            Path tmp = Path.of(compareFile + ".writing.xlsx");
            EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(rows);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        sb.append(String.format(Locale.ROOT, "%s 已开%d期 新规则 %d直%d组 | 加动态调整 %d直%d组 | %s，写回%d行%n",
                name, scored, oldZ, oldG, newZ, newG,
                take ? "直选没有减少，已加入" : "直选减少，未改", written));
    }

    private static void applyDynamicTrend(StringBuilder sb, String name, boolean pl3, String histFile, String trendFile) {
        loadTrend(trendFile, pl3);
        TenRule rule = trendRule(pl3);
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (rule == null || cache == null) {
            sb.append(name).append(" 没有规则\n");
            return;
        }
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        Map<String, Integer> qhIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
        }
        int oldZ = 0;
        int oldG = 0;
        int newZ = 0;
        int newG = 0;
        int scored = 0;
        Map<Integer, String> freshByIdx = new HashMap<>();
        for (TrendDraw draw : cache.draws) {
            Integer idx = qhIndex.get(trimToEmpty(draw.qh));
            if (idx == null || idx < 40 || trimToEmpty(draw.realHm).isEmpty()) {
                continue;
            }
            int id = code(digits[idx]);
            int[] oldBets = parseIds(draw.bets);
            int[] fresh = dynamicTickets(digits, idx, pl3, rule);
            freshByIdx.put(idx, csv(fresh));
            if (has(oldBets, id)) {
                oldZ++;
            }
            if (groupHit(oldBets, id)) {
                oldG++;
            }
            if (has(fresh, id)) {
                newZ++;
            }
            if (groupHit(fresh, id)) {
                newG++;
            }
            scored++;
        }
        boolean take = newZ >= oldZ;
        if (take) {
            for (TrendDraw draw : cache.draws) {
                Integer idx = qhIndex.get(trimToEmpty(draw.qh));
                if (idx != null && idx >= 40) {
                    String next = freshByIdx.get(idx);
                    if (next != null) {
                        draw.bets = next;
                    }
                    continue;
                }
                if (trimToEmpty(draw.realHm).isEmpty()) {
                    draw.bets = csv(dynamicTickets(digits, digits.length, pl3, rule));
                }
            }
            cache.note = String.format(Locale.ROOT,
                    "近%d期 新规则 %d直%d组，动态调整 %d直%d组，直选没有减少，已加入",
                    scored, oldZ, oldG, newZ, newG);
            saveTrend(trendFile, pl3);
        }
        sb.append(String.format(Locale.ROOT, "%s 已开%d期 新规则 %d直%d组 | 加动态调整 %d直%d组 | %s%n",
                name, scored, oldZ, oldG, newZ, newG, take ? "直选没有减少，已加入" : "直选减少，未改"));
    }

    /** 用最终胆码、双胆、七码重写对比表里已有的期，三码和大底不动。 */
    private static void regenCover(StringBuilder sb, String name, boolean pl3, String histFile,
                                   String compareFile, String sheet) throws Exception {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        Map<String, Integer> qhIndex = new HashMap<>();
        Map<String, Integer> realIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
            realIndex.put(padCode(hm.toString()), i);
        }
        int changed = 0;
        int danAny = 0;
        int danN = 0;
        int qiFull = 0;
        int qiN = 0;
        int shAny = 0;
        int shN = 0;
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
            if (idx < 40) {
                continue;
            }
            int at = Math.min(idx, digits.length);
            int[][] prefix = Arrays.copyOf(digits, at);
            String dan = coverPosLine(digitTop(prefix, pl3, 3));
            String qi = coverPosLine(digitTop(prefix, pl3, 7));
            String sh = coverShuangLine(shuangDan(prefix, pl3));
            if (!dan.equals(trimToEmpty(row.getAiDanMaHm()))
                    || !qi.equals(trimToEmpty(row.getDingWeiQm()))
                    || !sh.equals(trimToEmpty(row.getAiShuangDanHm()))) {
                changed++;
            }
            row.setAiDanMaHm(dan);
            row.setDingWeiQm(qi);
            row.setAiShuangDanHm(sh);
            int id = codeOf(row.getRealHm());
            if (id < 0) {
                continue;
            }
            int[] draw = {id / 100, (id / 10) % 10, id % 10};
            int[][] top3 = digitTop(prefix, pl3, 3);
            int[][] top7 = digitTop(prefix, pl3, 7);
            int danGot = 0;
            int qiGot = 0;
            for (int p = 0; p < 3; p++) {
                if (coverHas(top3[p], draw[p])) {
                    danGot++;
                }
                if (coverHas(top7[p], draw[p])) {
                    qiGot++;
                }
            }
            danN++;
            if (danGot > 0) {
                danAny++;
            }
            qiN++;
            if (qiGot == 3) {
                qiFull++;
            }
            boolean[] set = new boolean[10];
            for (int p = 0; p < 3; p++) {
                set[draw[p]] = true;
            }
            int[][] pairs = shuangDan(prefix, pl3);
            shN++;
            for (int[] pair : pairs) {
                if (set[pair[0]] && set[pair[1]]) {
                    shAny++;
                    break;
                }
            }
        }
        Path target = Path.of(compareFile);
        Path tmp = Path.of(compareFile + ".writing.xlsx");
        EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(rows);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        sb.append(String.format(Locale.ROOT, "%s 重写%d行 | 胆码%d/%d | 七码%d/%d | 双胆%d/%d%n",
                name, changed, danAny, danN, qiFull, qiN, shAny, shN));
    }

    private static String coverPosLine(int[][] top) {
        String[] name = {"百位", "十位", "个位"};
        StringBuilder sb = new StringBuilder();
        for (int p = 0; p < 3; p++) {
            if (p > 0) {
                sb.append(' ');
            }
            sb.append(name[p]).append(':');
            for (int i = 0; i < top[p].length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(top[p][i]);
            }
        }
        return sb.toString();
    }

    private static String coverShuangLine(int[][] pairs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            int a = Math.min(pairs[i][0], pairs[i][1]);
            int b = Math.max(pairs[i][0], pairs[i][1]);
            sb.append("组").append(i + 1).append(':').append(a).append(',').append(b);
        }
        return sb.toString();
    }

    private static boolean coverHas(int[] top, int digit) {
        for (int x : top) {
            if (x == digit) {
                return true;
            }
        }
        return false;
    }

    /** 短周期三码补到最近 500 期。已有行的预测不动，只补缺的期。 */
    private static void extendSanma(StringBuilder sb, String name, boolean pl3, String histFile,
                                    String compareFile, String sheet) throws Exception {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        TenRule rule = highRule(pl3);
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        Map<String, CompareVO> byQh = new HashMap<>();
        List<CompareVO> pending = new ArrayList<>();
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            if (trimToEmpty(row.getRealHm()).isEmpty()) {
                pending.add(row);
                continue;
            }
            if (!trimToEmpty(row.getQh()).isEmpty()) {
                byQh.put(row.getQh().trim(), row);
            }
        }
        int from = Math.max(40, digits.length - HISTORY_KEEP);
        List<CompareVO> out = new ArrayList<>();
        int added = 0;
        int kept = 0;
        int zx = 0;
        int grp = 0;
        int scored = 0;
        for (int i = from; i < digits.length; i++) {
            Hm hm = history.get(i);
            String qh = hm.getQh() == null ? "" : hm.getQh().trim();
            CompareVO row = byQh.remove(qh);
            if (row == null) {
                row = new CompareVO();
                row.setQh(qh);
                row.setRealHm(String.format(Locale.ROOT, "%03d", code(digits[i])));
                row.setAiRecommendHm(csv(publishTickets(digits, i, pl3, rule)));
                added++;
            } else {
                kept++;
                if (trimToEmpty(row.getAiRecommendHm()).isEmpty()) {
                    row.setAiRecommendHm(csv(publishTickets(digits, i, pl3, rule)));
                }
            }
            out.add(row);
            int id = codeOf(row.getRealHm());
            if (id < 0) {
                continue;
            }
            scored++;
            int[] ids = parseIds(row.getAiRecommendHm());
            if (hasId(ids, id)) {
                zx++;
            }
            if (groupHit(ids, id)) {
                grp++;
            }
        }
        out.addAll(pending);
        Path target = Path.of(compareFile);
        Path tmp = Path.of(compareFile + ".writing.xlsx");
        EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(out);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        sb.append(String.format(Locale.ROOT, "%s 短周期 保留%d行 补上%d行，已开%d期 %d直%d组%n",
                name, kept, added, scored, zx, grp));
    }

    /** 用最终出号重写对比表里的三码。已开期数计直选和组选。 */
    /**
     * 按当前留下的算法重写最近 500 期三码。每一期只用该期开奖前的数据。
     * 福彩3D 少留远期注、换进近期方法。排列三直组和最近两期的上期命中都不降低。未开奖的一行写成下一期 50 注。
     */
    private static void regenFiftyHistory(StringBuilder sb, String name, boolean pl3, String ascFile,
                                          String compareFile, String sheet) throws Exception {
        List<String> issues = new ArrayList<>();
        List<int[]> draws = new ArrayList<>();
        for (String raw : Files.readString(Path.of(ascFile)).split("\\R")) {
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
            draws.add(new int[]{d1.charAt(0) - '0', d2.charAt(0) - '0', d3.charAt(0) - '0'});
        }
        int[][] digits = new int[draws.size()][3];
        Map<String, Integer> qhIndex = new HashMap<>();
        for (int i = 0; i < draws.size(); i++) {
            digits[i] = draws.get(i);
            String qh = issues.get(i);
            qhIndex.put(qh, i);
            if (qh.startsWith("20") && qh.length() > 2) {
                qhIndex.put(qh.substring(2), i);
            }
        }
        Blend recipe = blendAt(digits, digits.length, pl3);
        int from = Math.max(40, digits.length - HISTORY_KEEP);
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        int changed = 0;
        int scored = 0;
        int zx = 0;
        int grp = 0;
        String nextBets = csv(blendTickets(recipe, digits, digits.length));
        String lastIssue = issues.get(issues.size() - 1);
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            String qh = trimToEmpty(row.getQh());
            Integer idx = qh.isEmpty() ? null : qhIndex.get(qh);
            if (idx == null) {
                if (trimToEmpty(row.getRealHm()).isEmpty() || laterIssue(qh, lastIssue)) {
                    if (!nextBets.equals(trimToEmpty(row.getAiHm()))
                            || !nextBets.equals(trimToEmpty(row.getAiRecommendHm()))) {
                        changed++;
                    }
                    row.setAiHm(nextBets);
                    row.setAiRecommendHm(nextBets);
                }
                continue;
            }
            if (idx < from) {
                continue;
            }
            String bets = csv(blendTickets(recipe, digits, idx));
            if (!bets.equals(trimToEmpty(row.getAiHm())) || !bets.equals(trimToEmpty(row.getAiRecommendHm()))) {
                changed++;
            }
            row.setAiHm(bets);
            row.setAiRecommendHm(bets);
            int id = codeOf(row.getRealHm());
            if (id < 0) {
                continue;
            }
            scored++;
            int[] ids = parseIds(bets);
            if (hasId(ids, id)) {
                zx++;
            }
            if (groupHit(ids, id)) {
                grp++;
            }
        }
        Path target = Path.of(compareFile);
        Path tmp = Path.of(compareFile + ".writing.xlsx");
        EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(rows);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        sb.append(String.format(Locale.ROOT, "%s %s 重写%d行，已开%d期 %d直%d组 下一期已写入%n",
                name, recipe.note, changed, scored, zx, grp));
    }

    /** 期号比最后一期已开奖更大。表里的 26322 和文本里的 2026321 按去掉世纪后的期号比。 */
    private static boolean laterIssue(String qh, String lastIssue) {
        long q = issueKey(qh);
        long last = issueKey(lastIssue);
        return q > 0 && last > 0 && q > last;
    }

    private static long issueKey(String qh) {
        if (qh == null || qh.isEmpty() || !qh.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        String s = qh;
        if (s.startsWith("20") && s.length() > 5) {
            s = s.substring(2);
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void regenSanma(StringBuilder sb, String name, boolean pl3, String histFile,
                                   String compareFile, String sheet) throws Exception {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        TenRule rule = highRule(pl3);
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        Map<String, Integer> qhIndex = new HashMap<>();
        Map<String, Integer> realIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
            realIndex.put(padCode(hm.toString()), i);
        }
        int changed = 0;
        int scored = 0;
        int zx = 0;
        int grp = 0;
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
            if (idx < 40) {
                continue;
            }
            int at = Math.min(idx, digits.length);
            String bets = csv(publishTickets(digits, at, pl3, rule));
            if (!bets.equals(row.getAiRecommendHm() == null ? "" : row.getAiRecommendHm().trim())) {
                changed++;
            }
            row.setAiRecommendHm(bets);
            int id = codeOf(row.getRealHm());
            if (id < 0) {
                continue;
            }
            scored++;
            int[] ids = parseIds(bets);
            if (hasId(ids, id)) {
                zx++;
            }
            if (groupHit(ids, id)) {
                grp++;
            }
        }
        Path target = Path.of(compareFile);
        Path tmp = Path.of(compareFile + ".writing.xlsx");
        EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(rows);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        sb.append(String.format(Locale.ROOT, "%s 重写%d行，已开%d期 %d直%d组%n", name, changed, scored, zx, grp));
    }

    /** 用已保存的大趋势规则，按最终出号重写最近 500 期。未开奖的一行留在末尾。 */
    private static void regenTrend(StringBuilder sb, String name, boolean pl3, String histFile, String trendFile) {
        loadTrend(trendFile, pl3);
        TenRule rule = trendRule(pl3);
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (rule == null || cache == null) {
            sb.append(name).append(" 没有规则\n");
            return;
        }
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        int from = Math.max(40, digits.length - HISTORY_KEEP);
        List<TrendDraw> pending = new ArrayList<>();
        if (cache.draws != null) {
            for (TrendDraw draw : cache.draws) {
                if (trimToEmpty(draw.realHm).isEmpty()) {
                    pending.add(draw);
                }
            }
        }
        List<TrendDraw> draws = new ArrayList<>();
        int zx = 0;
        int grp = 0;
        for (int i = from; i < digits.length; i++) {
            TrendDraw draw = new TrendDraw();
            Hm hm = history.get(i);
            draw.qh = hm.getQh() == null ? "" : hm.getQh().trim();
            draw.bets = csv(publishTickets(digits, i, pl3, rule));
            draw.realHm = String.format(Locale.ROOT, "%03d", code(digits[i]));
            draws.add(draw);
            int id = code(digits[i]);
            int[] ids = parseIds(draw.bets);
            if (hasId(ids, id)) {
                zx++;
            }
            if (groupHit(ids, id)) {
                grp++;
            }
        }
        int opened = draws.size();
        draws.addAll(pending);
        cache.draws = draws;
        cache.note = String.format(Locale.ROOT, "近%d期 %s %d直%d组",
                opened, pl3 ? "热号和值" : "动态调整", zx, grp);
        saveTrend(trendFile, pl3);
        sb.append(String.format(Locale.ROOT, "%s %s%n", name, cache.note));
    }

    private static int[] firstCore(int[] bets) {
        if (bets == null || bets.length == 0) {
            return new int[0];
        }
        if (bets.length <= TREND_OUT) {
            return bets;
        }
        return Arrays.copyOf(bets, TREND_OUT);
    }

    private static Map<String, String> oldRecommends(String[] backups) {
        Map<String, String> out = new HashMap<>();
        if (backups == null) {
            return out;
        }
        for (String path : backups) {
            if (path == null || !Files.exists(Path.of(path))) {
                continue;
            }
            List<CompareVO> rows = EasyExcel.read(path).head(CompareVO.class).sheet().doReadSync();
            int fifteen = 0;
            int other = 0;
            for (CompareVO row : rows) {
                if (row == null || row.getQh() == null || row.getQh().isBlank()) {
                    continue;
                }
                String text = row.getAiRecommendHm() == null ? "" : row.getAiRecommendHm().trim();
                int n = text.isEmpty() ? 0 : text.split(",").length;
                if (n == 15) {
                    fifteen++;
                } else if (n > 0) {
                    other++;
                }
            }
            if (fifteen == 0 || fifteen < other) {
                continue;
            }
            for (CompareVO row : rows) {
                if (row == null || row.getQh() == null || row.getQh().isBlank()) {
                    continue;
                }
                String text = row.getAiRecommendHm() == null ? "" : row.getAiRecommendHm().trim();
                if (!text.isEmpty()) {
                    out.putIfAbsent(row.getQh().trim(), text);
                }
            }
            break;
        }
        return out;
    }

    /** 只重写三码推荐号码，不动大趋势文件。 */
    private static void replaySanma() throws Exception {
        replayGame("福彩3D", false, "D:/彩票/3D.xlsx", "D:/彩票/3D对比.xlsx", "D:/彩票/3D大趋势.txt", "3D比对结果", false);
        replayGame("排列三", true, "D:/彩票/排列三.xlsx", "D:/彩票/排列三对比.xlsx", "D:/彩票/排列三大趋势.txt", "排列三比对结果", false);
    }

    /** 用已经留下的大趋势规则重写 20 注。不重新选规则，避免换掉原来 15 注里的直选。 */
    private static void rewriteTrendIssued(String name, boolean pl3, String histFile, String trendFile) {
        loadTrend(trendFile, pl3);
        TenRule rule = trendRule(pl3);
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (rule == null || cache == null) {
            System.out.println(name + " 大趋势没有规则");
            return;
        }
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        Map<String, Integer> qhIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
        }
        int changed = 0;
        int scored = 0;
        int zx = 0;
        int grp = 0;
        int lost = 0;
        for (TrendDraw draw : cache.draws) {
            Integer idx = qhIndex.get(trimToEmpty(draw.qh));
            if (idx == null || idx < 40) {
                if (idx == null && trimToEmpty(draw.realHm).isEmpty()) {
                    draw.bets = csv(issuedTickets(digits, digits.length, pl3, rule));
                    changed++;
                }
                continue;
            }
            int[] old = parseIds(draw.bets);
            int[] core = old.length >= TREND_OUT ? Arrays.copyOf(old, TREND_OUT)
                    : clipTo(tenTickets(digits, idx, pl3, rule), TREND_OUT);
            int[] next = joinBets(core, extraFive(digits, idx, pl3, rule, core, supplementMode(pl3, rule)));
            int id = code(digits[idx]);
            if (has(old, id) && !has(next, id)) {
                lost++;
            }
            String bets = csv(next);
            if (!bets.equals(trimToEmpty(draw.bets))) {
                changed++;
            }
            draw.bets = bets;
            scored++;
            if (has(next, id)) {
                zx++;
            }
            if (groupHit(next, id)) {
                grp++;
            }
        }
        if (lost > 0) {
            System.out.println(name + " 大趋势有 " + lost + " 期已中直选对不上，没有写文件");
            return;
        }
        String extra = supplementName(pl3, rule);
        if (cache.note == null || !cache.note.contains("补5")) {
            cache.note = (cache.note == null ? "" : cache.note) + " " + extra;
        }
        saveTrend(trendFile, pl3);
        System.out.println(name + " 大趋势改写 " + changed + " 期。已开 " + scored
                + " 期里 " + zx + " 个直选，" + grp + " 个直选+组选");
    }

    private static void replayGame(String name, boolean pl3, String histFile, String compareFile,
                                   String trendFile, String sheet, boolean writeTrend) throws Exception {
        List<Hm> history = readHistory(histFile);
        int[][] digits = digitsOf(history);
        System.out.println(name + " 开奖 " + digits.length + " 期，规则 " + highRule(pl3).text());
        List<CompareVO> rows = EasyExcel.read(compareFile).head(CompareVO.class).sheet().doReadSync();
        Map<String, Integer> qhIndex = new HashMap<>();
        Map<String, Integer> realIndex = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            Hm hm = history.get(i);
            if (hm.getQh() != null && !hm.getQh().isBlank()) {
                qhIndex.put(hm.getQh().trim(), i);
            }
            realIndex.put(padCode(hm.toString()), i);
        }
        int changed = 0;
        int scored = 0;
        int zx = 0;
        int grp = 0;
        int missed = 0;
        int lost = 0;
        for (CompareVO row : rows) {
            if (row == null) {
                continue;
            }
            int idx = histIndex(row.getQh(), row.getRealHm(), qhIndex, realIndex, digits.length);
            if (idx < 40) {
                missed++;
                continue;
            }
            String bets = csv(issuedTickets(digits, idx, pl3, highRule(pl3)));
            int id = codeOf(row.getRealHm());
            if (id >= 0 && hasId(parseIds(row.getAiRecommendHm()), id) && !hasId(parseIds(bets), id)) {
                lost++;
            }
            if (!bets.equals(row.getAiRecommendHm() == null ? "" : row.getAiRecommendHm().trim())) {
                changed++;
            }
            row.setAiRecommendHm(bets);
            if (id < 0) {
                continue;
            }
            scored++;
            int[] ids = parseIds(bets);
            if (hasId(ids, id)) {
                zx++;
            }
            if (groupHit(ids, id)) {
                grp++;
            }
        }
        if (lost > 0) {
            System.out.println(name + " 三码有 " + lost + " 期已中直选对不上，没有写文件");
            return;
        }
        Path target = Path.of(compareFile);
        Path tmp = Path.of(compareFile + ".writing.xlsx");
        EasyExcel.write(tmp.toString(), CompareVO.class).sheet(sheet).doWrite(rows);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        System.out.println(name + " 三码写回 " + rows.size() + " 行，改了 " + changed + " 行，对不上期号 " + missed
                + "。已开 " + scored + " 期里 " + zx + " 个直选，" + grp + " 个直选+组选");
        System.out.println(name + " 近8" + marksN(digits, Math.max(40, digits.length - 8), digits.length, pl3, highRule(pl3), SANMA_OUT));
        if (!writeTrend) {
            return;
        }

        computeTrend(digits, pl3);
        TrendCache cache = pl3 ? plTrendCache : sdTrendCache;
        if (cache == null) {
            System.out.println(name + " 大趋势没有规则");
            return;
        }
        cache.draws = new ArrayList<>();
        int from = Math.max(40, digits.length - HISTORY_KEEP);
        int trendZx = 0;
        int trendGrp = 0;
        int trendN = 0;
        for (int i = from; i < digits.length; i++) {
            TrendDraw draw = new TrendDraw();
            Hm hm = history.get(i);
            draw.qh = hm.getQh() == null ? "" : hm.getQh().trim();
            draw.bets = trendCsv(digits, i, pl3);
            draw.realHm = String.format(Locale.ROOT, "%03d", code(digits[i]));
            cache.draws.add(draw);
            int[] ids = parseIds(draw.bets);
            int id = code(digits[i]);
            trendN++;
            if (hasId(ids, id)) {
                trendZx++;
            }
            if (groupHit(ids, id)) {
                trendGrp++;
            }
        }
        saveTrend(trendFile, pl3);
        System.out.println(name + " 大趋势写下 " + cache.draws.size() + " 期。"
                + trendNote(pl3) + "。这 " + trendN + " 期里 " + trendZx + " 个直选，" + trendGrp + " 个直选+组选");
    }

    private static List<Hm> readHistory(String file) {
        List<Hm> raw = EasyExcel.read(file).head(Hm.class).sheet().doReadSync();
        List<Hm> out = new ArrayList<>();
        for (Hm hm : raw) {
            if (hm == null) {
                continue;
            }
            String a = oneCharDigit(hm.getQ1());
            String b = oneCharDigit(hm.getQ2());
            String c = oneCharDigit(hm.getQ3());
            if (a == null || b == null || c == null) {
                continue;
            }
            out.add(Hm.builder().qh(hm.getQh()).q1(a).q2(b).q3(c).build());
        }
        return out;
    }

    private static String oneCharDigit(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        char ch = s.trim().charAt(s.trim().length() - 1);
        return ch >= '0' && ch <= '9' ? String.valueOf(ch) : null;
    }

    private static int histIndex(String qh, String real, Map<String, Integer> qhIndex,
                                 Map<String, Integer> realIndex, int n) {
        if (qh != null && !qh.isBlank()) {
            Integer ix = qhIndex.get(qh.trim());
            if (ix != null) {
                return ix;
            }
        }
        if (real != null && !real.isBlank()) {
            Integer ix = realIndex.get(padCode(real));
            if (ix != null) {
                return ix;
            }
            return -1;
        }
        return n;
    }

    private static String padCode(String s) {
        if (s == null) {
            return "000";
        }
        String t = s.trim();
        if (t.length() >= 3) {
            return t.substring(t.length() - 3);
        }
        return "0".repeat(3 - t.length()) + t;
    }

    private static int codeOf(String real) {
        if (real == null || real.isBlank()) {
            return -1;
        }
        String t = padCode(real);
        if (t.length() != 3 || !Character.isDigit(t.charAt(0))
                || !Character.isDigit(t.charAt(1)) || !Character.isDigit(t.charAt(2))) {
            return -1;
        }
        return Integer.parseInt(t);
    }

    private static int[] parseIds(String csv) {
        if (csv == null || csv.isBlank()) {
            return new int[0];
        }
        String[] parts = csv.split(",");
        int[] ids = new int[parts.length];
        int n = 0;
        for (String part : parts) {
            String t = part.trim();
            if (t.length() != 3) {
                continue;
            }
            ids[n++] = Integer.parseInt(t);
        }
        return n == ids.length ? ids : Arrays.copyOf(ids, n);
    }

    private static boolean hasId(int[] ids, int id) {
        for (int p : ids) {
            if (p == id) {
                return true;
            }
        }
        return false;
    }

    /** 近 100 期按直选、再按直选+组选留下。前 100 期用来丢掉只贴着近窗的规则。 */
    private static void hitScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 100);
        int priorFrom = Math.max(40, from - 100);
        sb.append("===== ").append(name).append(" =====\n");
        TenRule current = highRule(pl3);
        Hit30 now = scoreLookN(digits, from, n, pl3, current, SANMA_OUT);
        int[] priorNow = countLookN(digits, priorFrom, from, pl3, current, SANMA_OUT);
        sb.append(String.format(Locale.ROOT, "现行 近100 %d直%d组 前100 %d直%d组 %s%n",
                now.zx, now.grp, priorNow[0], priorNow[1], current.text()));
        List<TenRule> bases = scanBases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> top = new ArrayList<>();
        int bi = 0;
        for (TenRule baseRule : bases) {
            if ((bi++ % 400) == 0) {
                System.out.println(name + " 命中 " + bi + "/" + bases.size());
            }
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCacheN(digits, times, cache, rule, SANMA_OUT);
                        if (hit.sticky > 0 || hit.overlap() >= 0.75 || hit.zx < 1) {
                            continue;
                        }
                        keepCount(top, hit, 12);
                    }
                }
            }
        }
        fillPrior(digits, priorFrom, from, pl3, top, SANMA_OUT);
        top.sort(Flow1000Ranker::countOrder);
        sb.append("---- 直选优先 ----\n");
        int shown = 0;
        for (Hit30 hit : top) {
            if (shown >= 8) {
                break;
            }
            sb.append(String.format(Locale.ROOT, "近100 %d直%d组 前100 %d直%d组 重合%.0f%% %s%n",
                    hit.zx, hit.grp, hit.priorZ, hit.priorG, hit.overlap() * 100, hit.rule.text()));
            shown++;
        }
        Hit30 lock = null;
        for (Hit30 hit : top) {
            if (hit.priorZ < 1) {
                continue;
            }
            if (lock == null || countOrder(hit, lock) < 0) {
                lock = hit;
            }
        }
        if (lock == null && !top.isEmpty()) {
            lock = top.get(0);
        }
        if (lock == null) {
            sb.append("没有可用规则。\n");
            return;
        }
        sb.append("留下 ").append(lock.rule.text()).append('\n');
        sb.append(String.format(Locale.ROOT, "近100 %d直%d组 前100 %d直%d组 重合%.0f%%%n",
                lock.zx, lock.grp, lock.priorZ, lock.priorG, lock.overlap() * 100));
        sb.append("下一期15注 ").append(csv(clipSanma(tenTickets(digits, n, pl3, lock.rule)))).append('\n');
        sb.append(String.format(Locale.ROOT,
                "LOCKHIT kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d keep=%d zx=%d grp=%d priorZ=%d priorG=%d%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut, lock.rule.keep,
                lock.zx, lock.grp, lock.priorZ, lock.priorG));
    }

    private static int countOrder(Hit30 a, Hit30 b) {
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        if (a.grp != b.grp) {
            return Integer.compare(b.grp, a.grp);
        }
        if (a.priorZ != b.priorZ) {
            return Integer.compare(b.priorZ, a.priorZ);
        }
        if (a.priorG != b.priorG) {
            return Integer.compare(b.priorG, a.priorG);
        }
        return Double.compare(a.overlap(), b.overlap());
    }

    private static void keepCount(List<Hit30> top, Hit30 hit, int limit) {
        top.add(hit);
        top.sort(Flow1000Ranker::countOrder);
        while (top.size() > limit) {
            top.remove(top.size() - 1);
        }
    }

    /** 对照几条直选相同的规则，看最近几期谁还能中，并试按开奖前 30 期换规则。 */
    private static void peekRules(int[][] digits, boolean pl3) {
        List<TenRule> rules = pl3 ? plPeek() : sdPeek();
        int n = digits.length;
        int from = Math.max(40, n - 115);
        System.out.println("===== " + (pl3 ? "排列三" : "福彩3D") + " =====");
        for (TenRule rule : rules) {
            int[] hit = countLookN(digits, from, n, pl3, rule, SANMA_OUT);
            System.out.println(hit[0] + "直" + hit[1] + "组 近12"
                    + marksN(digits, Math.max(from, n - 12), n, pl3, rule, SANMA_OUT)
                    + " " + rule.text());
        }
        int zx = 0;
        int grp = 0;
        int nper = 0;
        for (int t = from; t < n; t++) {
            TenRule picked = rules.get(0);
            int bestZ = -1;
            int bestG = -1;
            int selFrom = Math.max(40, t - 30);
            for (TenRule rule : rules) {
                int[] hit = countLookN(digits, selFrom, t, pl3, rule, SANMA_OUT);
                if (hit[0] > bestZ || (hit[0] == bestZ && hit[1] > bestG)) {
                    bestZ = hit[0];
                    bestG = hit[1];
                    picked = rule;
                }
            }
            int[] bets = clipSanma(tenTickets(digits, t, pl3, picked));
            int id = code(digits[t]);
            nper++;
            if (has(bets, id)) {
                zx++;
            }
            if (groupHit(bets, id)) {
                grp++;
            }
        }
        System.out.println("开奖前30期换规则 " + nper + " 期 " + zx + "直" + grp + "组");
    }

    private static List<TenRule> sdPeek() {
        List<TenRule> rules = new ArrayList<>();
        TenRule a = new TenRule(9, 30, 7, 2, 2, 1, -1);
        a.decay = 0.92;
        a.cut = 2;
        rules.add(a);
        TenRule b = new TenRule(9, 10, 2, 3, 5, 0, 1);
        b.cut = 2;
        rules.add(b);
        TenRule c = new TenRule(9, 30, 7, 2, 2, 1, -1);
        c.decay = 0.92;
        c.cut = 2;
        c.fresh = 6;
        rules.add(c);
        TenRule d = new TenRule(9, 20, 6, 3, 2, 1, -1);
        d.cut = 8;
        d.keep = 8;
        rules.add(d);
        TenRule e = new TenRule(9, 20, 3, 4, 5, 1, 1);
        e.decay = 0.92;
        e.cut = 2;
        e.fresh = 6;
        rules.add(e);
        return rules;
    }

    private static List<TenRule> plPeek() {
        List<TenRule> rules = new ArrayList<>();
        TenRule a = new TenRule(9, 100, 3, 3, 3, 0, -1);
        a.cut = 2;
        rules.add(a);
        TenRule b = new TenRule(9, 60, 3, 5, 4, 1, 1);
        b.cut = 2;
        b.fresh = 6;
        rules.add(b);
        TenRule c = new TenRule(9, 60, 3, 5, 4, 1, 1);
        c.cut = 2;
        rules.add(c);
        TenRule d = new TenRule(9, 20, 3, 4, 5, 1, 1);
        d.decay = 0.92;
        d.cut = 2;
        d.fresh = 6;
        rules.add(d);
        TenRule e = new TenRule(9, 30, 3, 5, 4, 1, 1);
        e.decay = 0.92;
        e.cut = 2;
        e.fresh = 6;
        rules.add(e);
        return rules;
    }

    /** 30 期窗口里，每期用再往前 20 期直选最多的规则出票，并试两条规则拼 15 注。 */
    private static void mix30(int[][] digits, boolean pl3) {
        List<TenRule> rules = direct30(pl3);
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        System.out.println("===== " + (pl3 ? "排列三" : "福彩3D") + " =====");
        for (TenRule rule : rules) {
            int[] hit = countLookN(digits, from, n, pl3, rule, SANMA_OUT);
            System.out.println("固定 " + hit[0] + "直" + hit[1] + "组 " + rule.text());
        }
        int[] one = switch30(digits, from, n, pl3, rules, false);
        int[] blend = switch30(digits, from, n, pl3, rules, true);
        int[] onePrior = switch30(digits, priorFrom, from, pl3, rules, false);
        int[] blendPrior = switch30(digits, priorFrom, from, pl3, rules, true);
        System.out.println("换规则 近30 " + one[0] + "直" + one[1] + "组 前30 " + onePrior[0] + "直" + onePrior[1] + "组");
        System.out.println("两条拼 近30 " + blend[0] + "直" + blend[1] + "组 前30 " + blendPrior[0] + "直" + blendPrior[1] + "组");
    }

    private static int[] switch30(int[][] digits, int from, int end, boolean pl3, List<TenRule> rules, boolean blend) {
        int zx = 0;
        int grp = 0;
        for (int t = from; t < end; t++) {
            int selFrom = Math.max(40, t - 20);
            TenRule first = rules.get(0);
            TenRule second = rules.size() > 1 ? rules.get(1) : first;
            int bestZ = -1;
            int bestG = -1;
            int secondZ = -1;
            int secondG = -1;
            for (TenRule rule : rules) {
                int[] hit = countLookN(digits, selFrom, t, pl3, rule, SANMA_OUT);
                if (hit[0] > bestZ || (hit[0] == bestZ && hit[1] > bestG)) {
                    second = first;
                    secondZ = bestZ;
                    secondG = bestG;
                    bestZ = hit[0];
                    bestG = hit[1];
                    first = rule;
                } else if (hit[0] > secondZ || (hit[0] == secondZ && hit[1] > secondG)) {
                    secondZ = hit[0];
                    secondG = hit[1];
                    second = rule;
                }
            }
            int[] bets;
            if (!blend) {
                bets = clipSanma(tenTickets(digits, t, pl3, first));
            } else {
                bets = blendTickets(digits, t, pl3, first, second);
            }
            int id = code(digits[t]);
            if (has(bets, id)) {
                zx++;
            }
            if (groupHit(bets, id)) {
                grp++;
            }
        }
        return new int[]{zx, grp};
    }

    private static int[] blendTickets(int[][] digits, int end, boolean pl3, TenRule first, TenRule second) {
        int[] a = tenTickets(digits, end, pl3, first);
        int[] b = tenTickets(digits, end, pl3, second);
        int[] out = new int[SANMA_OUT];
        boolean[] used = new boolean[1000];
        int n = 0;
        n = takeSome(out, used, n, a, 8);
        n = takeSome(out, used, n, b, SANMA_OUT);
        if (n < SANMA_OUT) {
            n = takeSome(out, used, n, a, SANMA_OUT);
        }
        return Arrays.copyOf(out, n);
    }

    private static int takeSome(int[] out, boolean[] used, int n, int[] src, int limit) {
        if (src == null) {
            return n;
        }
        for (int id : src) {
            if (n >= limit || id < 0 || id > 999 || used[id]) {
                continue;
            }
            used[id] = true;
            out[n++] = id;
        }
        return n;
    }

    private static List<TenRule> direct30(boolean pl3) {
        List<TenRule> rules = new ArrayList<>();
        if (pl3) {
            TenRule a = new TenRule(9, 30, 3, 2, 6, 2, -1);
            a.decay = 0.92;
            a.cut = 12;
            a.keep = 8;
            rules.add(a);
            TenRule b = new TenRule(9, 30, 3, 2, 5, 2, -1);
            b.decay = 0.92;
            b.cut = 12;
            b.keep = 8;
            rules.add(b);
            TenRule c = new TenRule(9, 30, 2, 3, 8, 2, -1);
            c.cut = 12;
            c.keep = 8;
            rules.add(c);
            TenRule d = new TenRule(9, 30, 4, 4, 3, 2, -1);
            d.decay = 0.92;
            d.cut = 12;
            d.keep = 8;
            rules.add(d);
            return rules;
        }
        TenRule a = new TenRule(9, 30, 4, 5, 2, 1, -1);
        a.cut = 8;
        a.keep = 8;
        rules.add(a);
        TenRule b = new TenRule(3, 30, 8, 4, 2, 1, -1);
        b.cut = 2;
        b.fresh = 6;
        rules.add(b);
        TenRule c = new TenRule(9, 30, 2, 3, 5, 0, 1);
        c.cut = 2;
        rules.add(c);
        TenRule d = new TenRule(4, 30, 5, 3, 2);
        d.cut = 2;
        rules.add(d);
        return rules;
    }

    /** 数据窗口固定 30 期。近 30 期按直选、再按直选+组选留下。 */
    private static void w30Scan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 100);
        int longFrom = Math.max(40, n - 100);
        sb.append("===== ").append(name).append(" =====\n");
        TenRule current = highRule(pl3);
        int[] now30 = countLookN(digits, from, n, pl3, current, SANMA_OUT);
        int[] nowPrior = countLookN(digits, priorFrom, from, pl3, current, SANMA_OUT);
        sb.append(String.format(Locale.ROOT, "现行 近30 %d直%d组 再前100 %d直%d组 %s%n",
                now30[0], now30[1], nowPrior[0], nowPrior[1], current.text()));
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<TenRule> bases = span30Bases();
        List<Hit30> top = new ArrayList<>();
        Hit30 raw = null;
        int bi = 0;
        for (TenRule baseRule : bases) {
            if ((bi++ % 800) == 0) {
                System.out.println(name + " 30期 " + bi + "/" + bases.size());
            }
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 3, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCacheN(digits, times, cache, rule, SANMA_OUT);
                        if (hit.zx >= 1 && (raw == null || countOrder(hit, raw) < 0)) {
                            raw = hit;
                        }
                        if (hit.sticky > 0 || hit.overlap() >= 0.75 || hit.zx < 1) {
                            continue;
                        }
                        keepCount(top, hit, 12);
                    }
                }
            }
        }
        if (raw != null) {
            sb.append(String.format(Locale.ROOT, "不看黏连 近30 %d直%d组 重合%.0f%% %s%n",
                    raw.zx, raw.grp, raw.overlap() * 100, raw.rule.text()));
        }
        fillPrior(digits, priorFrom, from, pl3, top, SANMA_OUT);
        top.sort(Flow1000Ranker::countOrder);
        int shown = 0;
        for (Hit30 hit : top) {
            if (shown >= 8) {
                break;
            }
            int[] longer = countLookN(digits, longFrom, n, pl3, hit.rule, SANMA_OUT);
            sb.append(String.format(Locale.ROOT, "近30 %d直%d组 近100 %d直%d组 再前100 %d直%d组 重合%.0f%% %s%n",
                    hit.zx, hit.grp, longer[0], longer[1], hit.priorZ, hit.priorG, hit.overlap() * 100, hit.rule.text()));
            shown++;
        }
        Hit30 lock = null;
        for (Hit30 hit : top) {
            if (hit.priorZ < 1) {
                continue;
            }
            if (lock == null || countOrder(hit, lock) < 0) {
                lock = hit;
            }
        }
        if (lock == null && !top.isEmpty()) {
            lock = top.get(0);
        }
        if (lock == null) {
            sb.append("没有可用规则。\n");
            return;
        }
        int[] longer = countLookN(digits, longFrom, n, pl3, lock.rule, SANMA_OUT);
        sb.append("近12").append(marksN(digits, Math.max(40, n - 12), n, pl3, lock.rule, SANMA_OUT)).append('\n');
        sb.append(String.format(Locale.ROOT,
                "LOCK30 kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d keep=%d zx=%d grp=%d longZ=%d longG=%d priorZ=%d priorG=%d%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut, lock.rule.keep,
                lock.zx, lock.grp, longer[0], longer[1], lock.priorZ, lock.priorG));
    }

    private static List<TenRule> span30Bases() {
        List<TenRule> out = new ArrayList<>();
        int w = 30;
        double[] decays = {1, 0.92};
        int[] keeps = {8, 10, 12};
        for (int a = 2; a <= 8; a++) {
            for (int b = 2; b <= 8; b++) {
                for (int c = 2; c <= 8; c++) {
                    int prod = a * b * c;
                    if (prod < 12 || prod > 64) {
                        continue;
                    }
                    addW30(out, w, a, b, c, decays, keeps);
                }
            }
        }
        int[][] wide = {
                {10, 3, 2}, {10, 2, 3}, {3, 10, 2}, {2, 10, 3}, {3, 2, 10}, {2, 3, 10},
                {9, 2, 2}, {2, 9, 2}, {2, 2, 9}, {8, 3, 2}, {3, 8, 2}, {2, 3, 8},
                {6, 4, 2}, {4, 6, 2}, {2, 4, 6}
        };
        for (int[] sh : wide) {
            addW30(out, w, sh[0], sh[1], sh[2], decays, keeps);
        }
        return out;
    }

    private static void addW30(List<TenRule> out, int w, int a, int b, int c, double[] decays, int[] keeps) {
        for (double decay : decays) {
            for (int kind : new int[]{2, 3, 4, 9}) {
                TenRule near = new TenRule(kind, w, a, b, c);
                near.decay = decay;
                near.cut = 2;
                out.add(near);
                if (kind != 9) {
                    TenRule far = new TenRule(kind, w, a, b, c);
                    far.decay = decay;
                    far.cut = 6;
                    out.add(far);
                    TenRule scored = new TenRule(kind, w, a, b, c);
                    scored.decay = decay;
                    scored.cut = 1;
                    out.add(scored);
                }
            }
            TenRule jump = new TenRule(4, w, a, b, c);
            jump.decay = decay;
            jump.cut = 5;
            jump.keep = 8;
            out.add(jump);
            for (int cut : new int[]{8, 12}) {
                for (int keep : keeps) {
                    TenRule mix = new TenRule(9, w, a, b, c);
                    mix.decay = decay;
                    mix.cut = cut;
                    mix.keep = keep;
                    out.add(mix);
                }
            }
        }
    }

    /** 同一套格子换更长或更短的窗口，看近 100 期还能不能多中直选。 */
    private static void spanScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 100);
        int priorFrom = Math.max(40, from - 100);
        sb.append("===== ").append(name).append(" =====\n");
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<TenRule> bases = new ArrayList<>();
        int[] windows = {10, 30, 40, 60, 100};
        double[] decays = {1, 0.92};
        for (int w : windows) {
            for (int a = 2; a <= 8; a++) {
                for (int b = 2; b <= 8; b++) {
                    for (int c = 2; c <= 8; c++) {
                        int prod = a * b * c;
                        if (prod < 12 || prod > 64) {
                            continue;
                        }
                        for (double decay : decays) {
                            for (int kind : new int[]{2, 3, 9}) {
                                TenRule rule = new TenRule(kind, w, a, b, c);
                                rule.decay = decay;
                                rule.cut = 2;
                                bases.add(rule);
                            }
                            TenRule mix = new TenRule(9, w, a, b, c);
                            mix.decay = decay;
                            mix.cut = 8;
                            mix.keep = 10;
                            bases.add(mix);
                        }
                    }
                }
            }
        }
        List<Hit30> top = new ArrayList<>();
        int bi = 0;
        for (TenRule baseRule : bases) {
            if ((bi++ % 800) == 0) {
                System.out.println(name + " 窗口 " + bi + "/" + bases.size());
            }
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = baseRule.cut == 8 ? new int[]{0} : new int[]{0, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCacheN(digits, times, cache, rule, SANMA_OUT);
                        if (hit.sticky > 0 || hit.overlap() >= 0.75 || hit.zx < 1) {
                            continue;
                        }
                        keepCount(top, hit, 12);
                    }
                }
            }
        }
        fillPrior(digits, priorFrom, from, pl3, top, SANMA_OUT);
        top.sort(Flow1000Ranker::countOrder);
        int shown = 0;
        for (Hit30 hit : top) {
            if (shown >= 8) {
                break;
            }
            sb.append(String.format(Locale.ROOT, "近100 %d直%d组 前100 %d直%d组 重合%.0f%% %s%n",
                    hit.zx, hit.grp, hit.priorZ, hit.priorG, hit.overlap() * 100, hit.rule.text()));
            shown++;
        }
        Hit30 lock = null;
        for (Hit30 hit : top) {
            if (hit.priorZ < 1) {
                continue;
            }
            if (lock == null || countOrder(hit, lock) < 0) {
                lock = hit;
            }
        }
        if (lock == null && !top.isEmpty()) {
            lock = top.get(0);
        }
        if (lock == null) {
            sb.append("没有可用规则。\n");
            return;
        }
        sb.append(String.format(Locale.ROOT,
                "LOCKWIDE kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d keep=%d zx=%d grp=%d priorZ=%d priorG=%d %s%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut, lock.rule.keep,
                lock.zx, lock.grp, lock.priorZ, lock.priorG, lock.rule.text()));
    }

    /**
     * 15 注、近 20 期。近 5 期直选、组选排在最前，其次才是这 20 期的直选、组选。
     * 前 20 期只在同一档里拆平。
     */
    private static void cut15Scan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - SANMA_LOOK);
        int priorFrom = Math.max(40, from - SANMA_LOOK);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append("最近开奖");
        for (int t = Math.max(0, n - SANMA_RECENT); t < n; t++) {
            sb.append(String.format(Locale.ROOT, " %03d", code(digits[t])));
        }
        sb.append('\n');
        TenRule currentRule = highRule(pl3);
        Hit30 head = scoreLookN(digits, from, n, pl3, currentRule, SANMA_OUT);
        int[] priorNow = countLookN(digits, priorFrom, from, pl3, currentRule, SANMA_OUT);
        sb.append(String.format(Locale.ROOT,
                "现行15注 近%d %d直%d组 末两期%d 近20 %d直%d组 前20 %d直%d组 重合%.0f%% %s%n",
                SANMA_RECENT, head.lateZx, head.lateGrp, head.late2, head.zx, head.grp,
                priorNow[0], priorNow[1], head.overlap() * 100, currentRule.text()));
        sb.append("现行近8").append(marksN(digits, Math.max(from, n - 8), n, pl3, currentRule, SANMA_OUT)).append('\n');
        List<TenRule> bases = scanBases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> top = new ArrayList<>();
        List<Hit30> band = new ArrayList<>();
        int seen = 0;
        int passed = 0;
        int caught = 0;
        int bi = 0;
        for (TenRule baseRule : bases) {
            if ((bi++ % 400) == 0) {
                System.out.println(name + " 基 " + bi + "/" + bases.size());
            }
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        seen++;
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCacheN(digits, times, cache, rule, SANMA_OUT);
                        if (hit.sticky > 0 || hit.overlap() >= 0.75 || (hit.zx < 1 && hit.last == 0)) {
                            continue;
                        }
                        passed++;
                        if (hit.last > 0) {
                            caught++;
                        }
                        keepC15(top, hit, 12);
                        if (band.isEmpty() || c15Primary(hit, band.get(0)) < 0) {
                            band.clear();
                            band.add(hit);
                        } else if (c15Primary(hit, band.get(0)) == 0) {
                            band.add(hit);
                        }
                    }
                }
            }
        }
        sb.append("基规则 ").append(bases.size()).append(" 打分 ").append(seen)
                .append(" 通过 ").append(passed).append(" 最新一期有中 ").append(caught).append('\n');
        if (band.isEmpty()) {
            sb.append("15注没有可用规则。\n");
            return;
        }
        band.sort(Flow1000Ranker::c15Order);
        if (band.size() > 40) {
            band.subList(40, band.size()).clear();
        }
        fillPrior(digits, priorFrom, from, pl3, band, SANMA_OUT);
        fillPrior(digits, priorFrom, from, pl3, top, SANMA_OUT);
        sb.append("---- 最新一期直组优先 ----\n");
        printC15(sb, top, 8);
        Hit30 lock = band.get(0);
        for (Hit30 hit : band) {
            int prior = Integer.compare(hit.priorZ, lock.priorZ);
            if (prior == 0) {
                prior = Integer.compare(hit.priorG, lock.priorG);
            }
            if (prior == 0) {
                prior = Double.compare(lock.overlap(), hit.overlap());
            }
            if (prior > 0) {
                lock = hit;
            }
        }
        sb.append("同档 ").append(band.size()).append(" 条，前20期只用来拆平。\n");
        sb.append("留下 ").append(lock.rule.text()).append('\n');
        sb.append(String.format(Locale.ROOT,
                "近5 %d直%d组 末两期%d 近20 %d直%d组 前20 %d直%d组 重合%.0f%%%n",
                lock.lateZx, lock.lateGrp, lock.late2, lock.zx, lock.grp,
                lock.priorZ, lock.priorG, lock.overlap() * 100));
        sb.append("留下近8").append(marksN(digits, Math.max(from, n - 8), n, pl3, lock.rule, SANMA_OUT)).append('\n');
        sb.append("下一期15注 ").append(csv(clipSanma(tenTickets(digits, n, pl3, lock.rule)))).append('\n');
        sb.append(String.format(Locale.ROOT,
                "LOCK15 kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d keep=%d lateZ=%d lateG=%d zx=%d grp=%d late2=%d priorZ=%d%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut, lock.rule.keep,
                lock.lateZx, lock.lateGrp, lock.zx, lock.grp, lock.late2, lock.priorZ));
    }

    private static int c15Primary(Hit30 a, Hit30 b) {
        if (a.last != b.last) {
            return Integer.compare(b.last, a.last);
        }
        if (a.lateZx != b.lateZx) {
            return Integer.compare(b.lateZx, a.lateZx);
        }
        if (a.lateGrp != b.lateGrp) {
            return Integer.compare(b.lateGrp, a.lateGrp);
        }
        if (a.late2 != b.late2) {
            return Integer.compare(b.late2, a.late2);
        }
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        if (a.grp != b.grp) {
            return Integer.compare(b.grp, a.grp);
        }
        return 0;
    }

    private static int c15Order(Hit30 a, Hit30 b) {
        int c = c15Primary(a, b);
        if (c != 0) {
            return c;
        }
        return Double.compare(a.overlap(), b.overlap());
    }

    private static void keepC15(List<Hit30> top, Hit30 hit, int limit) {
        top.add(hit);
        top.sort(Flow1000Ranker::c15Order);
        while (top.size() > limit) {
            top.remove(top.size() - 1);
        }
    }

    private static void printC15(StringBuilder sb, List<Hit30> top, int limit) {
        int shown = 0;
        for (Hit30 hit : top) {
            if (shown >= limit) {
                break;
            }
            sb.append(String.format(Locale.ROOT,
                    "最新%s 近5 %d直%d组 末两期%d 近20 %d直%d组 前20 %d直%d组 重合%.0f%% %s%n",
                    lastWord(hit.last), hit.lateZx, hit.lateGrp, hit.late2, hit.zx, hit.grp,
                    hit.priorZ, hit.priorG, hit.overlap() * 100, hit.rule.text()));
            shown++;
        }
    }

    /** 最近 30 期、只计前 10 注。最后两期至少组选命中的规则优先。 */
    private static void cut10Scan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append("最近开奖");
        for (int t = Math.max(0, n - 2); t < n; t++) {
            sb.append(String.format(Locale.ROOT, " %03d", code(digits[t])));
        }
        sb.append('\n');
        TenRule currentRule = highRule(pl3);
        Hit30 full = scoreLook(digits, from, n, pl3, currentRule);
        Hit30 head = scoreLookN(digits, from, n, pl3, currentRule, 10);
        sb.append(String.format(Locale.ROOT, "现行20注 近30 %d直%d组 末两期中%d %s%n",
                full.zx, full.grp, full.late2, currentRule.text()));
        sb.append(String.format(Locale.ROOT, "现行前10 近30 %d直%d组 末两期中%d 重合%.0f%%%n",
                head.zx, head.grp, head.late2, head.overlap() * 100));
        sb.append("前10近12").append(marksN(digits, Math.max(from, n - 12), n, pl3, currentRule, 10)).append('\n');
        List<TenRule> bases = todayBases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> byWindow = new ArrayList<>();
        List<Hit30> byTail = new ArrayList<>();
        for (TenRule baseRule : bases) {
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            int[] freshSet = (baseRule.cut == 8 || baseRule.cut == 12) ? new int[]{0} : new int[]{0, 6};
            for (int fresh : freshSet) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCacheN(digits, times, cache, rule, 10);
                        if (hit.sticky > 0 || hit.overlap() >= 0.75 || hit.zx < 1) {
                            continue;
                        }
                        keepCut(byWindow, hit, 12);
                        if (hit.late2 >= 1) {
                            keepCut(byTail, hit, 12);
                        }
                    }
                }
            }
        }
        fillPrior(digits, priorFrom, from, pl3, byWindow, 10);
        fillPrior(digits, priorFrom, from, pl3, byTail, 10);
        sb.append("---- 近30期直选更高 ----\n");
        printCut(sb, byWindow, 8);
        sb.append("---- 末两期有中，且近30期至少1个直选 ----\n");
        if (byTail.isEmpty()) {
            sb.append("没有。\n");
        } else {
            printCut(sb, byTail, 8);
        }
        int bestZx = byWindow.isEmpty() ? 0 : byWindow.get(0).zx;
        Hit30 lock = byWindow.isEmpty() ? null : byWindow.get(0);
        for (Hit30 hit : byWindow) {
            if (hit.zx < bestZx) {
                break;
            }
            if (hit.priorZ > lock.priorZ || (hit.priorZ == lock.priorZ && hit.priorG > lock.priorG)) {
                lock = hit;
            }
        }
        if (lock == null) {
            sb.append("10注没有可用规则。\n");
            return;
        }
        if (lock.priorZ < 1) {
            sb.append("前30期没有直选，对照写在上面。\n");
        }
        sb.append("留下 ").append(lock.rule.text()).append('\n');
        sb.append("留下近12").append(marksN(digits, Math.max(from, n - 12), n, pl3, lock.rule, 10)).append('\n');
        sb.append("下一期10注 ").append(csv(clipTo(tenTickets(digits, n, pl3, lock.rule), 10))).append('\n');
        sb.append(String.format(Locale.ROOT,
                "LOCK10 kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d keep=%d zx=%d grp=%d late2=%d priorZ=%d%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut, lock.rule.keep,
                lock.zx, lock.grp, lock.late2, lock.priorZ));
    }

    private static void keepCut(List<Hit30> top, Hit30 hit, int limit) {
        top.add(hit);
        top.sort(Flow1000Ranker::cut10Order);
        while (top.size() > limit) {
            top.remove(top.size() - 1);
        }
    }

    private static void fillPrior(int[][] digits, int from, int end, boolean pl3, List<Hit30> top, int keep) {
        for (Hit30 hit : top) {
            int[] prior = countLookN(digits, from, end, pl3, hit.rule, keep);
            hit.priorZ = prior[0];
            hit.priorG = prior[1];
        }
    }

    private static void printCut(StringBuilder sb, List<Hit30> top, int limit) {
        int shown = 0;
        for (Hit30 hit : top) {
            if (shown >= limit) {
                break;
            }
            sb.append(String.format(Locale.ROOT, "末两期%d 近30 %d直%d组 前30 %d直%d组 重合%.0f%% %s%n",
                    hit.late2, hit.zx, hit.grp, hit.priorZ, hit.priorG, hit.overlap() * 100, hit.rule.text()));
            shown++;
        }
    }

    private static int cut10Order(Hit30 a, Hit30 b) {
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        if (a.grp != b.grp) {
            return Integer.compare(b.grp, a.grp);
        }
        if (a.late2 != b.late2) {
            return Integer.compare(b.late2, a.late2);
        }
        return Double.compare(a.overlap(), b.overlap());
    }

    private static Hit30 scoreLookN(int[][] digits, int from, int end, boolean pl3, TenRule rule, int keep) {
        int len = Math.max(0, end - from);
        int[] times = new int[len];
        int[][] cache = new int[len][];
        for (int i = 0; i < len; i++) {
            times[i] = from + i;
            cache[i] = tenBase(digits, times[i], pl3, rule);
        }
        return scoreCacheN(digits, times, cache, rule, keep);
    }

    private static int[] countLookN(int[][] digits, int from, int end, boolean pl3, TenRule rule, int keep) {
        Hit30 hit = scoreLookN(digits, from, end, pl3, rule, keep);
        return new int[]{hit.zx, hit.grp};
    }

    private static Hit30 scoreCacheN(int[][] digits, int[] times, int[][] cache, TenRule rule, int keep) {
        Hit30 hit = new Hit30();
        hit.rule = rule;
        hit.slots = keep;
        int[] prev = null;
        int stickyAt = Math.max(8, (keep * 4) / 5);
        for (int i = 0; i < times.length; i++) {
            int[] bets = clipTo(compose(digits, times[i], cache[i], rule), keep);
            int id = code(digits[times[i]]);
            boolean direct = has(bets, id);
            boolean group = groupHit(bets, id);
            if (direct) {
                hit.zx++;
                if (i >= times.length - 8) {
                    hit.tail++;
                }
                if (i == times.length - 1) {
                    hit.last = 2;
                }
            } else if (i == times.length - 1 && group) {
                hit.last = 1;
            }
            if (group) {
                hit.grp++;
                if (i >= times.length - 8) {
                    hit.tailGrp++;
                }
            }
            if (i >= times.length - SANMA_RECENT) {
                if (direct) {
                    hit.lateZx++;
                }
                if (group) {
                    hit.lateGrp++;
                }
            }
            if (i >= times.length - 2 && (direct || group)) {
                hit.late2++;
            }
            if (prev != null) {
                int share = intersect(prev, bets);
                hit.share += share;
                hit.pairs++;
                if (share >= stickyAt) {
                    hit.sticky++;
                }
            }
            prev = bets;
        }
        rule.zx = hit.zx;
        rule.grp = hit.grp;
        return hit;
    }

    private static int[] clipTo(int[] bets, int keep) {
        if (bets == null) {
            return new int[0];
        }
        if (bets.length <= keep) {
            return bets;
        }
        return Arrays.copyOf(bets, keep);
    }

    private static String marksN(int[][] digits, int from, int end, boolean pl3, TenRule rule, int keep) {
        StringBuilder sb = new StringBuilder();
        for (int t = from; t < end; t++) {
            int[] bets = clipTo(tenTickets(digits, t, pl3, rule), keep);
            int id = code(digits[t]);
            if (has(bets, id)) {
                sb.append(String.format(Locale.ROOT, " 直%03d", id));
            } else if (groupHit(bets, id)) {
                sb.append(String.format(Locale.ROOT, " 组%03d", id));
            } else {
                sb.append(String.format(Locale.ROOT, " 失%03d", id));
            }
        }
        return sb.toString();
    }

    private static int lateOrder(Hit30 a, Hit30 b) {
        if (a.tail != b.tail) {
            return Integer.compare(b.tail, a.tail);
        }
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        if (a.grp != b.grp) {
            return Integer.compare(b.grp, a.grp);
        }
        return Double.compare(a.overlap(), b.overlap());
    }

    /** 最新开奖离上一期多远，以及它在不在热位、冷位格子里。 */
    private static void explainMiss(StringBuilder sb, int[][] digits, int end, boolean pl3, TenRule rule, int draw) {
        int prev = end > 0 ? code(digits[end - 1]) : draw;
        sb.append(String.format(Locale.ROOT, "最新%03d 离上期%03d 差%d位", draw, prev, posHamming(draw, prev)));
        int[] take = {Math.min(10, Math.max(1, rule.a)), Math.min(10, Math.max(1, rule.b)), Math.min(10, Math.max(1, rule.c))};
        if (rule.kind == 2 || rule.kind == 3 || rule.kind == 9) {
            int hotKind = rule.kind == 3 ? 3 : 2;
            TenRule hot = new TenRule(hotKind, rule.window, rule.a, rule.b, rule.c);
            hot.decay = rule.decay;
            sb.append(rule.kind == 3 ? " 冷格" : " 热格").append(inCross(boxPos(digits, end, hot), take, draw) ? "有" : "无");
            if (rule.kind == 9) {
                TenRule cold = new TenRule(3, rule.window, rule.a, rule.b, rule.c);
                sb.append(" 冷格").append(inCross(boxPos(digits, end, cold), take, draw) ? "有" : "无");
            }
        }
        sb.append('\n');
    }

    private static boolean inCross(double[][] pos, int[] take, int id) {
        int[] a = topK(pos[0], take[0]);
        int[] b = topK(pos[1], take[1]);
        int[] c = topK(pos[2], take[2]);
        int x = id / 100;
        int y = (id / 10) % 10;
        int z = id % 10;
        return contains(a, x) && contains(b, y) && contains(c, z);
    }

    private static boolean contains(int[] xs, int v) {
        for (int x : xs) {
            if (x == v) {
                return true;
            }
        }
        return false;
    }

    private static List<TenRule> todayBases() {
        return shapeBases(30, 16, 48, false);
    }

    /** 15 注扫描用。格子放到 64 注再截前 15，跳号排序两种衰减都留。 */
    private static List<TenRule> scanBases() {
        List<TenRule> out = shapeBases(SANMA_LOOK, 12, 64, true);
        int[][] wide = {
                {10, 3, 2}, {10, 2, 3}, {3, 10, 2}, {2, 10, 3}, {3, 2, 10}, {2, 3, 10},
                {8, 3, 2}, {3, 8, 2}, {2, 3, 8}, {6, 4, 2}, {4, 6, 2}, {2, 4, 6}
        };
        double[] decays = {1, 0.92};
        for (int[] sh : wide) {
            for (double decay : decays) {
                for (int kind : new int[]{2, 3, 9}) {
                    for (int cut : new int[]{1, 2, 6}) {
                        TenRule rule = new TenRule(kind, SANMA_LOOK, sh[0], sh[1], sh[2]);
                        rule.decay = decay;
                        rule.cut = cut;
                        out.add(rule);
                    }
                }
            }
        }
        for (double decay : decays) {
            TenRule six = new TenRule(5, SANMA_LOOK, 0, 0, 0);
            six.decay = decay;
            out.add(six);
        }
        return out;
    }

    /** 热冷格子。window 是每位冷热用的期数，minProd 是格子注数下限。 */
    private static List<TenRule> shapeBases(int window, int minProd) {
        return shapeBases(window, minProd, 48, false);
    }

    private static List<TenRule> shapeBases(int window, int minProd, int maxProd, boolean farAlways) {
        List<TenRule> out = new ArrayList<>();
        double[] decays = {1, 0.92};
        int[] keeps = {8, 10, 12, 15};
        for (int a = 2; a <= 8; a++) {
            for (int b = 2; b <= 8; b++) {
                for (int c = 2; c <= 8; c++) {
                    int prod = a * b * c;
                    if (prod < minProd || prod > maxProd) {
                        continue;
                    }
                    for (double decay : decays) {
                        for (int cut : new int[]{1, 2}) {
                            TenRule mix = new TenRule(9, window, a, b, c);
                            mix.decay = decay;
                            mix.cut = cut;
                            out.add(mix);
                        }
                        for (int cut : new int[]{8, 12}) {
                            for (int keep : keeps) {
                                if (keep > 12 && window > SANMA_LOOK) {
                                    continue;
                                }
                                TenRule mix = new TenRule(9, window, a, b, c);
                                mix.decay = decay;
                                mix.cut = cut;
                                mix.keep = keep;
                                out.add(mix);
                            }
                        }
                        for (int kind : new int[]{2, 3}) {
                            TenRule near = new TenRule(kind, window, a, b, c);
                            near.decay = decay;
                            near.cut = 2;
                            out.add(near);
                            if (farAlways || decay > 0.99) {
                                TenRule far = new TenRule(kind, window, a, b, c);
                                far.decay = decay;
                                far.cut = 6;
                                out.add(far);
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /** 近号加跳号。只留下比现行更高的直选，或直选不掉、组选更多的规则。 */
    private static void jumpScan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        sb.append("===== ").append(name).append(" =====\n");
        Hit30 current = scoreLook(digits, from, n, pl3, highRule(pl3));
        int lastId = code(digits[n - 1]);
        sb.append(String.format(Locale.ROOT, "现行 重合%.0f%% %s 最新%s%03d%n",
                current.overlap() * 100, current.rule.text(), lastWord(current.last), lastId));
        List<TenRule> bases = jumpBases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> better = new ArrayList<>();
        List<Hit30> caught = new ArrayList<>();
        for (TenRule baseRule : bases) {
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            for (int fresh : new int[]{0, 6}) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCache(digits, times, cache, rule);
                        if (hit.zx < 4 || hit.overlap() >= 0.75) {
                            continue;
                        }
                        if (hit.zx > current.zx || (hit.zx == current.zx && hit.grp > current.grp)) {
                            keepBest(better, hit, 8);
                        } else if (hit.last > 0 && current.last == 0 && hit.grp >= current.grp - 1) {
                            keepBest(caught, hit, 6);
                        }
                    }
                }
            }
        }
        sb.append("基规则 ").append(bases.size()).append('\n');
        if (better.isEmpty()) {
            sb.append("没有规则在30期里超过现行的直选或组选。\n");
        } else {
            sb.append("---- 高于现行 ----\n");
            for (Hit30 hit : better) {
                if (priorFrom < from) {
                    int[] pg = countLook(digits, priorFrom, from, pl3, hit.rule);
                    hit.priorZ = pg[0];
                    hit.priorG = pg[1];
                }
                sb.append(String.format(Locale.ROOT, "重合%.0f%% 前30 %d直%d组 最新%s %s%n",
                        hit.overlap() * 100, hit.priorZ, hit.priorG, lastWord(hit.last), hit.rule.text()));
            }
        }
        if (!caught.isEmpty()) {
            sb.append("---- 组选差不多、最新一期命中 ----\n");
            for (Hit30 hit : caught) {
                sb.append(String.format(Locale.ROOT, "重合%.0f%% 最新%s %s%n",
                        hit.overlap() * 100, lastWord(hit.last), hit.rule.text()));
            }
        }
    }

    private static String lastWord(int last) {
        return last == 2 ? "直选" : last == 1 ? "组选" : "未中";
    }

    private static List<TenRule> jumpBases() {
        List<TenRule> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        double[] decays = {1, 0.92};
        int[] keeps = {8, 10, 14};
        int[] kinds = {2, 3, 4, 9};
        List<int[]> shapes = new ArrayList<>();
        for (int a = 1; a <= 7; a++) {
            for (int b = 1; b <= 7; b++) {
                for (int c = 1; c <= 7; c++) {
                    int prod = a * b * c;
                    if (prod >= 16 && prod <= 48) {
                        shapes.add(new int[]{a, b, c});
                    }
                }
            }
        }
        int[][] extra = {{6, 2, 4}, {5, 2, 4}, {7, 3, 2}, {10, 2, 2}, {2, 2, 10}, {5, 5, 5}, {8, 2, 3}, {3, 6, 2}};
        for (int[] sh : extra) {
            shapes.add(sh);
        }
        for (int[] sh : shapes) {
            for (int kind : kinds) {
                for (double decay : decays) {
                    if (kind == 3 && decay < 0.999) {
                        continue;
                    }
                    for (int keep : keeps) {
                        String key = kind + ":" + sh[0] + ":" + sh[1] + ":" + sh[2] + ":" + decay + ":" + keep;
                        if (!seen.add(key)) {
                            continue;
                        }
                        TenRule rule = new TenRule(kind, 30, sh[0], sh[1], sh[2]);
                        rule.decay = decay;
                        rule.cut = 5;
                        rule.keep = keep;
                        out.add(rule);
                    }
                }
            }
        }
        return out;
    }

    /** 30 期窗口。直选至少 4，组选尽量多，相邻两期不能基本是同一批号。 */
    private static void window30Scan(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int priorFrom = Math.max(40, from - 30);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append("期数 ").append(n).append(" 评估 ").append(from).append("..").append(n - 1);
        if (priorFrom < from) {
            sb.append(" 对照 ").append(priorFrom).append("..").append(from - 1);
        }
        sb.append('\n');
        Hit30 current = scoreLook(digits, from, n, pl3, highRule(pl3));
        sb.append(String.format(Locale.ROOT, "现行 重合%.0f%% 黏连%d/%d %s%n",
                current.overlap() * 100, current.sticky, current.pairs, current.rule.text()));
        sb.append("现行逐期").append(marks(digits, from, n, pl3, current.rule)).append('\n');
        sb.append("下一期 ").append(csv(sanma(digits, pl3))).append('\n');
        List<TenRule> bases = w30Bases();
        int[] times = new int[n - from];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
        }
        List<Hit30> passed = new ArrayList<>();
        List<Hit30> rich = new ArrayList<>();
        Hit30 bestAny = null;
        Hit30 bestHot = null;
        for (TenRule baseRule : bases) {
            int[][] cache = new int[times.length][];
            for (int i = 0; i < times.length; i++) {
                cache[i] = tenBase(digits, times[i], pl3, baseRule);
            }
            for (int fresh : new int[]{0, 6}) {
                for (int pos = -1; pos <= 2; pos++) {
                    int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                    for (int delta : deltas) {
                        TenRule rule = copyRule(baseRule, pos, delta, fresh);
                        Hit30 hit = scoreCache(digits, times, cache, rule);
                        if (bestAny == null || hitBetter(hit, bestAny)) {
                            bestAny = hit;
                        }
                        if ((rule.kind == 2 || rule.kind == 4 || rule.kind == 9)
                                && (bestHot == null || hitBetter(hit, bestHot))) {
                            bestHot = hit;
                        }
                        if (hit.zx >= 4) {
                            passed.add(hit);
                        } else if (hit.zx >= 3 && hit.overlap() < 0.75) {
                            keepBest(rich, hit, 8);
                        }
                    }
                }
            }
        }
        sb.append("基规则 ").append(bases.size()).append(" 直选>=4 ").append(passed.size()).append('\n');
        if (bestHot != null) {
            sb.append(String.format(Locale.ROOT, "热位或跟号最高 重合%.0f%% %s%n",
                    bestHot.overlap() * 100, bestHot.rule.text()));
        }
        List<Hit30> band = overlapBand(passed, 0.75);
        String bandName = "重合<75%";
        if (band.isEmpty()) {
            band = overlapBand(passed, 0.85);
            bandName = "重合<85%";
        }
        if (band.isEmpty()) {
            band = passed;
            bandName = "不限重合";
        }
        band.sort(Flow1000Ranker::hitOrder);
        sb.append("---- ").append(bandName).append(" 按组选 ----\n");
        int show = Math.min(12, band.size());
        for (int i = 0; i < show; i++) {
            Hit30 hit = band.get(i);
            sb.append(String.format(Locale.ROOT, "重合%.0f%% 黏连%d/%d %s%n",
                    hit.overlap() * 100, hit.sticky, hit.pairs, hit.rule.text()));
        }
        if (band.isEmpty()) {
            sb.append("没有规则在30期里直选到4。最高 ");
            if (bestAny != null) {
                sb.append(String.format(Locale.ROOT, "重合%.0f%% %s%n", bestAny.overlap() * 100, bestAny.rule.text()));
            } else {
                sb.append("无\n");
            }
            sb.append("---- 直选3且重合<75% 按组选 ----\n");
            for (Hit30 hit : rich) {
                sb.append(String.format(Locale.ROOT, "重合%.0f%% 黏连%d/%d %s%n",
                        hit.overlap() * 100, hit.sticky, hit.pairs, hit.rule.text()));
            }
            return;
        }
        int check = Math.min(8, band.size());
        Hit30 raw = band.get(0);
        Hit30 stable = null;
        for (int i = 0; i < check; i++) {
            Hit30 hit = band.get(i);
            if (priorFrom < from) {
                int[] pg = countLook(digits, priorFrom, from, pl3, hit.rule);
                hit.priorZ = pg[0];
                hit.priorG = pg[1];
            }
            sb.append(String.format(Locale.ROOT, "前30 %d直%d组 %s%n", hit.priorZ, hit.priorG, hit.rule.text()));
            if (stable == null && (hit.priorZ >= 2 || hit.priorG >= 5)) {
                stable = hit;
            }
        }
        Hit30 lock = raw;
        if (stable != null && raw.grp - stable.grp <= 2) {
            lock = stable;
        }
        sb.append("留下 ").append(lock.rule.text());
        sb.append(String.format(Locale.ROOT, " 重合%.0f%%%n", lock.overlap() * 100));
        sb.append("留下逐期").append(marks(digits, from, n, pl3, lock.rule)).append('\n');
        sb.append(String.format(Locale.ROOT,
                "LOCK kind=%d w=%d a=%d b=%d c=%d pos=%d d=%d decay=%.2f fresh=%d cut=%d zx=%d grp=%d%n",
                lock.rule.kind, lock.rule.window, lock.rule.a, lock.rule.b, lock.rule.c,
                lock.rule.pos, lock.rule.delta, lock.rule.decay, lock.rule.fresh, lock.rule.cut,
                lock.zx, lock.grp));
        for (int w : new int[]{20, 40}) {
            TenRule alt = new TenRule(lock.rule.kind, w, lock.rule.a, lock.rule.b, lock.rule.c, lock.rule.pos, lock.rule.delta);
            alt.decay = lock.rule.decay;
            alt.fresh = lock.rule.fresh;
            alt.cut = lock.rule.cut;
            Hit30 other = scoreLook(digits, from, n, pl3, alt);
            sb.append(String.format(Locale.ROOT, "同一规则窗%d 重合%.0f%% %s%n",
                    w, other.overlap() * 100, other.rule.text()));
        }
    }

    private static final class Hit30 {
        TenRule rule;
        int zx;
        int grp;
        int share;
        int pairs;
        int sticky;
        int priorZ = -1;
        int priorG = -1;
        /** 2 直选，1 只组选，0 未中。只看窗口最后一期。 */
        int last;
        /** 窗口末尾 8 期的直选次数，用来看最近是不是连着没中。 */
        int tail;
        /** 窗口末尾 8 期的组选次数，含直选。 */
        int tailGrp;
        /** 这组票实际比较的注数，用来算重合。20 注扫描保持 20。 */
        int slots = 20;
        /** 窗口最后两期里，直选或组选命中的期数。 */
        int late2;
        /** 窗口末尾近几期的直选、组选。组选含直选。 */
        int lateZx;
        int lateGrp;

        double overlap() {
            int n = slots <= 0 ? 20 : slots;
            return pairs == 0 ? 1 : share / (n * (double) pairs);
        }
    }

    private static boolean hitBetter(Hit30 a, Hit30 b) {
        if (a.zx != b.zx) {
            return a.zx > b.zx;
        }
        if (a.grp != b.grp) {
            return a.grp > b.grp;
        }
        return a.overlap() < b.overlap();
    }

    private static int hitOrder(Hit30 a, Hit30 b) {
        if (a.grp != b.grp) {
            return Integer.compare(b.grp, a.grp);
        }
        if (a.zx != b.zx) {
            return Integer.compare(b.zx, a.zx);
        }
        int c = Double.compare(a.overlap(), b.overlap());
        if (c != 0) {
            return c;
        }
        if (a.rule.fresh != b.rule.fresh) {
            return Integer.compare(a.rule.fresh, b.rule.fresh);
        }
        c = Double.compare(b.rule.decay, a.rule.decay);
        if (c != 0) {
            return c;
        }
        return Integer.compare(a.rule.pos, b.rule.pos);
    }

    private static List<Hit30> overlapBand(List<Hit30> hits, double maxOverlap) {
        List<Hit30> out = new ArrayList<>();
        for (Hit30 hit : hits) {
            if (hit.overlap() < maxOverlap) {
                out.add(hit);
            }
        }
        return out;
    }

    private static List<TenRule> w30Bases() {
        List<TenRule> out = new ArrayList<>();
        out.add(new TenRule(0, 30, 0, 0, 0));
        out.add(new TenRule(1, 30, 0, 0, 0));
        double[] decays = {1, 0.92};
        for (double decay : decays) {
            TenRule six = new TenRule(5, 30, 0, 0, 0);
            six.decay = decay;
            out.add(six);
        }
        int[][] wide = {{10, 2, 1}, {10, 1, 2}, {2, 10, 1}, {1, 10, 2}, {2, 1, 10}, {1, 2, 10},
                {10, 2, 2}, {2, 10, 2}, {2, 2, 10}, {5, 5, 5}};
        for (int a = 1; a <= 8; a++) {
            for (int b = 1; b <= 8; b++) {
                for (int c = 1; c <= 8; c++) {
                    int prod = a * b * c;
                    if (prod < 16 || prod > 48) {
                        continue;
                    }
                    addBox(out, a, b, c, decays);
                }
            }
        }
        for (int[] sh : wide) {
            addBox(out, sh[0], sh[1], sh[2], decays);
        }
        return out;
    }

    private static void addBox(List<TenRule> out, int a, int b, int c, double[] decays) {
        int prod = a * b * c;
        int[] cuts = prod <= 20 ? new int[]{0} : prod <= 48 ? new int[]{0, 1, 2, 4} : new int[]{1, 2};
            for (int cut : cuts) {
                TenRule cold = new TenRule(3, 30, a, b, c);
                cold.cut = cut;
                out.add(cold);
                if (cut == 1 || cut == 2) {
                    for (double decay : decays) {
                        TenRule mix = new TenRule(9, 30, a, b, c);
                        mix.decay = decay;
                        mix.cut = cut;
                        out.add(mix);
                    }
                }
            for (double decay : decays) {
                for (int kind : new int[]{2, 4}) {
                    TenRule rule = new TenRule(kind, 30, a, b, c);
                    rule.decay = decay;
                    rule.cut = cut;
                    out.add(rule);
                }
            }
        }
    }

    private static void keepBest(List<Hit30> top, Hit30 hit, int limit) {
        top.add(hit);
        top.sort(Flow1000Ranker::hitOrder);
        while (top.size() > limit) {
            top.remove(top.size() - 1);
        }
    }

    private static TenRule copyRule(TenRule src, int pos, int delta, int fresh) {
        TenRule rule = new TenRule(src.kind, src.window, src.a, src.b, src.c, pos, delta);
        rule.decay = src.decay;
        rule.fresh = fresh;
        rule.cut = src.cut;
        rule.keep = src.keep;
        return rule;
    }

    private static Hit30 scoreCache(int[][] digits, int[] times, int[][] cache, TenRule rule) {
        Hit30 hit = new Hit30();
        hit.rule = rule;
        int[] prev = null;
        for (int i = 0; i < times.length; i++) {
            int[] bets = compose(digits, times[i], cache[i], rule);
            int id = code(digits[times[i]]);
            boolean direct = has(bets, id);
            boolean group = groupHit(bets, id);
            if (direct) {
                hit.zx++;
                if (i >= times.length - 8) {
                    hit.tail++;
                }
                if (i == times.length - 1) {
                    hit.last = 2;
                }
            } else if (i == times.length - 1 && group) {
                hit.last = 1;
            }
            if (group) {
                hit.grp++;
                if (i >= times.length - 8) {
                    hit.tailGrp++;
                }
            }
            if (prev != null) {
                int share = intersect(prev, bets);
                hit.share += share;
                hit.pairs++;
                if (share >= 16) {
                    hit.sticky++;
                }
            }
            prev = bets;
        }
        rule.zx = hit.zx;
        rule.grp = hit.grp;
        return hit;
    }

    private static int[] compose(int[][] digits, int end, int[] base, TenRule rule) {
        int[] bets = base == null ? new int[0] : base;
        if (rule.pos >= 0) {
            int[] off = {0, 0, 0};
            off[rule.pos] = rule.delta;
            bets = applyShift(bets, off[0], off[1], off[2], true, false);
        }
        int[] ranked = bets;
        int lastId = end > 0 ? code(digits[end - 1]) : -1;
        int[] neigh = lastId >= 0 ? lastNeigh(lastId) : new int[0];
        if (rule.fresh > 0 && lastId >= 0) {
            bets = takeFill(bets, neigh, Math.max(0, 20 - rule.fresh));
        }
        if (lastId >= 0) {
            bets = oneLastGroup(bets, neigh, ranked, lastId);
        }
        return bets;
    }

    /**
     * 上一期开奖号本身不留。三个数字相同、顺序不同的可以留一注。
     * 空位先补上期邻号，再补原先排在后面的号。
     */
    private static int[] oneLastGroup(int[] bets, int[] neigh, int[] ranked, int lastId) {
        int group = groupKey(lastId);
        int members = 0;
        boolean exact = false;
        if (bets != null) {
            for (int id : bets) {
                if (groupKey(id) != group) {
                    continue;
                }
                members++;
                if (id == lastId) {
                    exact = true;
                }
            }
        }
        if (!exact && members <= 1) {
            return bets == null ? new int[0] : bets;
        }
        int kept = firstOther(bets, group, lastId);
        if (kept < 0) {
            kept = firstOther(ranked, group, lastId);
        }
        if (kept < 0) {
            kept = firstOther(neigh, group, lastId);
        }
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        f = fillExceptGroup(out, used, f, bets, group, kept, lastId);
        f = fillExceptGroup(out, used, f, neigh, group, kept, lastId);
        f = fillExceptGroup(out, used, f, ranked, group, kept, lastId);
        return Arrays.copyOf(out, f);
    }

    /** 同组里第一个不是上期开奖号的顺序。没有就返回 -1。 */
    private static int firstOther(int[] src, int group, int lastId) {
        if (src == null) {
            return -1;
        }
        for (int id : src) {
            if (id != lastId && groupKey(id) == group) {
                return id;
            }
        }
        return -1;
    }

    private static void directProbe(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        sb.append("===== ").append(name).append(" =====\n");
        hamLine(sb, digits, Math.max(1, n - 30), n, "近30");
        hamLine(sb, digits, Math.max(1, n - 60), Math.max(1, n - 30), "前30");
        hamLine(sb, digits, Math.max(1, n - 100), n, "近100");
        String[] names = {"现行", "邻号打底", "步长60", "步长30", "整注热200", "整注遗漏", "现行10加步长"};
        for (int scheme = 0; scheme < names.length; scheme++) {
            sb.append(names[scheme]);
            for (int[] span : new int[][]{{30, 0}, {30, 30}, {100, 0}}) {
                int end = n - span[1];
                int from = Math.max(40, end - span[0]);
                int[] sc = scoreScheme(digits, from, end, pl3, scheme);
                sb.append(String.format(Locale.ROOT, "  %s %d直%d组",
                        span[1] == 0 ? "近" + span[0] : "前" + span[0], sc[0], sc[1]));
            }
            sb.append('\n');
        }
        TenRule best = null;
        int bestZ = -1;
        int bestG = -1;
        double bestOv = 1;
        int seen = 0;
        int[] windows = {15, 30, 45};
        int[] kinds = {2, 3, 4};
        int[][] shapes = {{6, 2, 4}, {7, 3, 2}, {5, 3, 2}, {4, 4, 2}, {8, 2, 2}, {3, 3, 4}, {2, 4, 3}, {5, 2, 3}};
        for (int w : windows) {
            for (int kind : kinds) {
                for (int[] sh : shapes) {
                    for (int cut : new int[]{1, 2}) {
                        for (double decay : new double[]{1, 0.92}) {
                            TenRule base = new TenRule(kind, w, sh[0], sh[1], sh[2]);
                            base.decay = decay;
                            base.cut = cut;
                            for (int pos = -1; pos <= 2; pos++) {
                                int[] deltas = pos < 0 ? new int[]{0} : new int[]{-1, 1};
                                for (int delta : deltas) {
                                    TenRule rule = copyRule(base, pos, delta, 0);
                                    seen++;
                                    int[] now = scoreRule(digits, Math.max(40, n - 30), n, pl3, rule);
                                    if (now[3] > 0 || now[2] >= 750) {
                                        continue;
                                    }
                                    if (now[0] > bestZ || (now[0] == bestZ && now[1] > bestG)) {
                                        bestZ = now[0];
                                        bestG = now[1];
                                        bestOv = now[2] / 1000.0;
                                        best = rule;
                                        best.zx = now[0];
                                        best.grp = now[1];
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        sb.append("格子直选扫描 ").append(seen).append(" 条\n");
        if (best != null) {
            int[] prior = scoreRule(digits, Math.max(40, n - 60), Math.max(40, n - 30), pl3, best);
            int[] hundred = scoreRule(digits, Math.max(40, n - 100), n, pl3, best);
            sb.append(String.format(Locale.ROOT,
                    "直选最高 近30 %d直%d组 重合%.0f%% 前30 %d直%d组 近100 %d直%d组 %s%n",
                    bestZ, bestG, bestOv * 100, prior[0], prior[1], hundred[0], hundred[1], best.text()));
        }
    }

    private static void hamLine(StringBuilder sb, int[][] digits, int from, int end, String label) {
        int[] ham = new int[4];
        int periods = 0;
        for (int t = from; t < end; t++) {
            int h = posHamming(code(digits[t]), code(digits[t - 1]));
            ham[Math.min(3, h)]++;
            periods++;
        }
        sb.append(String.format(Locale.ROOT, "%s %d期 与上期差0/1/2/3位: %d %d %d %d%n",
                label, periods, ham[0], ham[1], ham[2], ham[3]));
    }

    /** 返回 直选、组选不含直选、重合千分比、黏连次数。 */
    private static int[] scoreScheme(int[][] digits, int from, int end, boolean pl3, int scheme) {
        int z = 0;
        int g = 0;
        int share = 0;
        int pairs = 0;
        int sticky = 0;
        int[] prev = null;
        for (int t = from; t < end; t++) {
            int[] bets = schemeTickets(digits, t, pl3, scheme);
            int id = code(digits[t]);
            if (has(bets, id)) {
                z++;
            } else if (groupHit(bets, id)) {
                g++;
            }
            if (prev != null) {
                int s = intersect(prev, bets);
                share += s;
                pairs++;
                if (s >= 16) {
                    sticky++;
                }
            }
            prev = bets;
        }
        int ov = pairs == 0 ? 1000 : (int) Math.round(share * 1000.0 / (20.0 * pairs));
        return new int[]{z, g, ov, sticky};
    }

    private static int[] scoreRule(int[][] digits, int from, int end, boolean pl3, TenRule rule) {
        int z = 0;
        int g = 0;
        int share = 0;
        int pairs = 0;
        int sticky = 0;
        int[] prev = null;
        for (int t = from; t < end; t++) {
            int[] bets = tenTickets(digits, t, pl3, rule);
            int id = code(digits[t]);
            if (has(bets, id)) {
                z++;
            } else if (groupHit(bets, id)) {
                g++;
            }
            if (prev != null) {
                int s = intersect(prev, bets);
                share += s;
                pairs++;
                if (s >= 16) {
                    sticky++;
                }
            }
            prev = bets;
        }
        int ov = pairs == 0 ? 1000 : (int) Math.round(share * 1000.0 / (20.0 * pairs));
        return new int[]{z, g, ov, sticky};
    }

    private static int[] schemeTickets(int[][] digits, int end, boolean pl3, int scheme) {
        int last = end > 0 ? code(digits[end - 1]) : 0;
        if (scheme == 0) {
            return tenTickets(digits, end, pl3, highRule(pl3));
        }
        int[] raw = switch (scheme) {
            case 1 -> takeFill(plusMinus(last), tenTickets(digits, end, pl3, highRule(pl3)), 6);
            case 2 -> stepBox(digits, end, 60, 3);
            case 3 -> stepBox(digits, end, 30, 3);
            case 4 -> codeRank(digits, end, true, 200);
            case 5 -> codeRank(digits, end, false, 0);
            default -> takeFill(tenTickets(digits, end, pl3, highRule(pl3)), stepBox(digits, end, 30, 3), 10);
        };
        return oneLastGroup(raw, plusMinus(last), raw, last);
    }

    private static int[] plusMinus(int id) {
        int[] out = new int[6];
        boolean[] used = new boolean[1000];
        int f = 0;
        int h = id / 100;
        int t = (id / 10) % 10;
        int u = id % 10;
        for (int d : new int[]{-1, 1}) {
            f = addPlain(out, used, f, ((h + d + 10) % 10) * 100 + t * 10 + u);
            f = addPlain(out, used, f, h * 100 + ((t + d + 10) % 10) * 10 + u);
            f = addPlain(out, used, f, h * 100 + t * 10 + ((u + d + 10) % 10));
        }
        return Arrays.copyOf(out, f);
    }

    /** 每位取近窗里最常见的增减步长，配成 20 注。 */
    private static int[] stepBox(int[][] digits, int end, int window, int take) {
        int[][] cnt = new int[3][10];
        int from = Math.max(1, end - window);
        for (int t = from; t < end; t++) {
            for (int p = 0; p < 3; p++) {
                cnt[p][Math.floorMod(digits[t][p] - digits[t - 1][p], 10)]++;
            }
        }
        int[][] top = new int[3][];
        for (int p = 0; p < 3; p++) {
            double[] s = new double[10];
            for (int i = 0; i < 10; i++) {
                s[i] = cnt[p][i];
            }
            top[p] = topK(s, take);
        }
        int nAll = take * take * take;
        int[] all = new int[nAll];
        double[] score = new double[nAll];
        int n = 0;
        int h = digits[end - 1][0];
        int t = digits[end - 1][1];
        int u = digits[end - 1][2];
        for (int a : top[0]) {
            for (int b : top[1]) {
                for (int c : top[2]) {
                    all[n] = Math.floorMod(h + a, 10) * 100 + Math.floorMod(t + b, 10) * 10 + Math.floorMod(u + c, 10);
                    score[n] = cnt[0][a] + cnt[1][b] + cnt[2][c];
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int c = Double.compare(score[j], score[i]);
            return c != 0 ? c : Integer.compare(all[i], all[j]);
        });
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < n && f < 20; i++) {
            f = addPlain(out, used, f, all[ord[i]]);
        }
        return Arrays.copyOf(out, f);
    }

    /** 整注热号或整注遗漏，取前 20。 */
    private static int[] codeRank(int[][] digits, int end, boolean hot, int window) {
        double[] score = new double[1000];
        if (hot) {
            int from = Math.max(0, end - window);
            for (int t = from; t < end; t++) {
                score[code(digits[t])] += 1 + (t - from) * 0.002;
            }
        } else {
            int[] seen = new int[1000];
            Arrays.fill(seen, -1);
            for (int t = 0; t < end; t++) {
                seen[code(digits[t])] = t;
            }
            for (int id = 0; id < 1000; id++) {
                score[id] = seen[id] < 0 ? end : (end - 1 - seen[id]);
            }
        }
        Integer[] ord = new Integer[1000];
        for (int i = 0; i < 1000; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (a, b) -> {
            int c = Double.compare(score[b], score[a]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[] out = new int[20];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int i = 0; i < 1000 && f < 20; i++) {
            f = addPlain(out, used, f, ord[i]);
        }
        return Arrays.copyOf(out, f);
    }

    private static int fillExceptGroup(int[] out, boolean[] used, int f, int[] src, int group, int kept, int lastId) {
        if (src == null) {
            return f;
        }
        for (int id : src) {
            if (f >= 20) {
                return f;
            }
            if (id == lastId || (groupKey(id) == group && id != kept)) {
                continue;
            }
            f = addPlain(out, used, f, id);
        }
        return f;
    }

    private static Hit30 scoreLook(int[][] digits, int from, int end, boolean pl3, TenRule rule) {
        int[] times = new int[Math.max(0, end - from)];
        int[][] cache = new int[times.length][];
        for (int i = 0; i < times.length; i++) {
            times[i] = from + i;
            cache[i] = tenBase(digits, times[i], pl3, rule);
        }
        return scoreCache(digits, times, cache, rule);
    }

    private static int[] countLook(int[][] digits, int from, int end, boolean pl3, TenRule rule) {
        int z = 0;
        int g = 0;
        for (int t = from; t < end; t++) {
            int[] bets = tenTickets(digits, t, pl3, rule);
            int id = code(digits[t]);
            if (has(bets, id)) {
                z++;
            }
            if (groupHit(bets, id)) {
                g++;
            }
        }
        return new int[]{z, g};
    }

    private static String marks(int[][] digits, int from, int end, boolean pl3, TenRule rule) {
        StringBuilder sb = new StringBuilder();
        for (int t = from; t < end; t++) {
            int[] bets = tenTickets(digits, t, pl3, rule);
            int id = code(digits[t]);
            if (has(bets, id)) {
                sb.append(String.format(Locale.ROOT, " 直%03d", id));
            } else if (groupHit(bets, id)) {
                sb.append(String.format(Locale.ROOT, " 组%03d", id));
            } else {
                sb.append(String.format(Locale.ROOT, " 失%03d", id));
            }
        }
        return sb.toString();
    }

    private static int intersect(int[] a, int[] b) {
        int n = 0;
        if (a == null || b == null) {
            return 0;
        }
        for (int x : a) {
            for (int y : b) {
                if (x == y) {
                    n++;
                    break;
                }
            }
        }
        return n;
    }

    /** 最近 10 期走期回测，并给出下一期 20 注。 */
    private static void tenReport(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - TEN_LOOK);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append("近10开奖");
        for (int t = from; t < n; t++) {
            sb.append(String.format(Locale.ROOT, " %03d", code(digits[t])));
        }
        sb.append('\n');
        TenRule best = highRule(pl3);
        scoreWindow(digits, from, n, pl3, best);
        sb.append("留下 ").append(best.text()).append('\n');
        sb.append("逐期");
        for (int t = from; t < n; t++) {
            int[] bets = sanma(Arrays.copyOf(digits, t), pl3);
            int id = code(digits[t]);
            if (has(bets, id)) {
                sb.append(String.format(Locale.ROOT, " 直%03d", id));
            } else if (groupHit(bets, id)) {
                sb.append(String.format(Locale.ROOT, " 组%03d", id));
            } else {
                sb.append(String.format(Locale.ROOT, " 失%03d", id));
            }
        }
        sb.append('\n');
        if (best.zx < 3) {
            sb.append("  近10走期直选未到3，用直选最高的那条。\n");
        }
        int[] next = sanma(digits, pl3);
        sb.append(describe(pl3)).append('\n');
        sb.append("下一期 ").append(csv(next)).append('\n');
    }

    /** 上一期预测对上开奖号，再给出纠偏后的下一期。 */
    private static void lastFix(StringBuilder sb, String name, int[][] digits, boolean pl3, int lastDraw) {
        int n = digits.length;
        int have = n > 0 ? code(digits[n - 1]) : -1;
        int[][] hist = digits;
        if (have != lastDraw) {
            hist = Arrays.copyOf(digits, n + 1);
            hist[n] = new int[]{lastDraw / 100, (lastDraw / 10) % 10, lastDraw % 10};
        }
        int end = hist.length;
        NearPick pick = defaultPick(pl3);
        int[] lastBets = rawTickets(hist, end - 1, pl3, pick);
        DailyFix fix = classifyMiss(lastBets, code(hist[end - 1]));
        int[] next = sanma(hist, pl3);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append(String.format(Locale.ROOT, "表内末号 %03d 用于纠偏的开奖 %03d%n", have, code(hist[end - 1])));
        sb.append("上期预测 ").append(csv(lastBets)).append('\n');
        sb.append(fix.text).append('\n');
        sb.append(describe(pl3)).append('\n');
        sb.append("下一期 ").append(csv(next)).append('\n');
    }

    /** 最近 30 期逐期现算，并给出下一期的 20 注。旧平移只作对照。 */
    private static void nearReport(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int zx = 0;
        int grp = 0;
        int lzx = 0;
        int lgrp = 0;
        int periods = 0;
        for (int t = from; t < n; t++) {
            periods++;
            int[][] hist = Arrays.copyOf(digits, t);
            int id = code(digits[t]);
            int[] bets = sanma(hist, pl3);
            int[] old = legacyShiftSanma(hist, pl3);
            if (has(bets, id)) {
                zx++;
            }
            if (groupHit(bets, id)) {
                grp++;
            }
            if (has(old, id)) {
                lzx++;
            }
            if (groupHit(old, id)) {
                lgrp++;
            }
        }
        int[] next = sanma(digits, pl3);
        sb.append("===== ").append(name).append(" =====\n");
        sb.append(String.format(Locale.ROOT, "近%d期 现算 %d直%d组 | 旧平移 %d直%d组%n",
                periods, zx, grp, lzx, lgrp));
        sb.append(describe(pl3)).append('\n');
        sb.append("下一期 ").append(csv(next)).append('\n');
    }

    private static void reportLocked(StringBuilder sb, String name, int[][] digits, boolean pl3) {
        int n = digits.length;
        for (int eval : new int[]{50, 200}) {
            int zx = 0;
            int grp = 0;
            int p500 = 0;
            int g500 = 0;
            int p250 = 0;
            int dw = 0;
            int dan = 0;
            int sh = 0;
            int from = n - eval;
            for (int t = from; t < n; t++) {
                int[][] hist = Arrays.copyOf(digits, t);
                int id = code(digits[t]);
                int[] ten = sanma(hist, pl3);
                int[] pool500 = pool(hist, pl3, 500);
                int[] pool250 = pool(hist, pl3, 250);
                int[][] top7 = digitTop(hist, pl3, 7);
                int[][] top3 = digitTop(hist, pl3, 3);
                int[][] pairs = shuangDan(hist, pl3);
                if (has(ten, id)) {
                    zx++;
                }
                if (groupHit(ten, id)) {
                    grp++;
                }
                if (has(pool500, id)) {
                    p500++;
                }
                if (groupHit(pool500, id)) {
                    g500++;
                }
                if (has(pool250, id)) {
                    p250++;
                }
                boolean all7 = true;
                boolean any3 = false;
                for (int p = 0; p < 3; p++) {
                    boolean h7 = false;
                    for (int x : top7[p]) {
                        if (x == digits[t][p]) {
                            h7 = true;
                            break;
                        }
                    }
                    if (!h7) {
                        all7 = false;
                    }
                    for (int x : top3[p]) {
                        if (x == digits[t][p]) {
                            any3 = true;
                            break;
                        }
                    }
                }
                if (all7) {
                    dw++;
                }
                if (any3) {
                    dan++;
                }
                boolean[] present = drawSet(digits[t]);
                for (int[] pair : pairs) {
                    if (present[pair[0]] && present[pair[1]]) {
                        sh++;
                        break;
                    }
                }
            }
            sb.append(String.format(Locale.ROOT,
                    "%s 近%d期 | 三码直选 %d 组选 %d | 大底500直选 %d 组选 %d | 过拟合250直选 %d | 七码 %d | 胆码 %d | 双胆 %d%n",
                    name, eval, zx, grp, p500, g500, p250, dw, dan, sh));
        }
    }

    private static void diagnose(int[][] d, String name, StringBuilder sb) {
        int n = d.length;
        int slots = 0;
        int rep = 0;
        int ham0 = 0;
        int ham1 = 0;
        int ham2 = 0;
        int anyPos = 0;
        int[] freq = new int[10];
        double s1 = 0;
        double s2 = 0;
        double prod = 0;
        double prev = 0;
        boolean hasPrev = false;
        for (int i = 1; i < n; i++) {
            int ham = 0;
            for (int p = 0; p < 3; p++) {
                slots++;
                freq[d[i][p]]++;
                if (d[i][p] == d[i - 1][p]) {
                    rep++;
                    ham++;
                }
            }
            int dist = 3 - ham;
            if (dist == 0) {
                ham0++;
            } else if (dist == 1) {
                ham1++;
            } else if (dist == 2) {
                ham2++;
            }
            if (ham > 0) {
                anyPos++;
            }
            int sum = d[i][0] + d[i][1] + d[i][2];
            if (hasPrev) {
                prod += prev * sum;
            }
            s1 += sum;
            s2 += (double) sum * sum;
            prev = sum;
            hasPrev = true;
        }
        int pairs = n - 2;
        double mean = s1 / (n - 1);
        double var = s2 / (n - 1) - mean * mean;
        double cov = pairs > 0 ? (prod - pairs * mean * mean) / pairs : 0;
        double corr = var > 1e-6 ? cov / var : 0;
        double exp = (n - 1) * 3 / 10.0;
        double chi = 0;
        for (int x = 0; x < 10; x++) {
            double df = freq[x] - exp;
            chi += df * df / exp;
        }
        int denom = Math.max(1, n - 1);
        sb.append(String.format(Locale.ROOT,
                "%s 期数=%d 同位重号=%.3f(理论0.100) 至少同位重=%.3f(0.271) 汉明1=%.3f(0.027) 和值相关=%.3f 数字卡方=%.1f%n",
                name, n, rep / (double) slots, anyPos / (double) denom, ham1 / (double) denom, corr, chi));
    }

    private static void runGame(String name, int[][] digits, StringBuilder sb) {
        int n = digits.length;
        int eval = n >= 2500 ? 300 : 200;
        int warm = 40;
        if (n < eval + warm + 120) {
            eval = Math.max(60, n - warm - 120);
        }
        int halfCut = n - eval / 2;
        sb.append("---------- ").append(name).append(" 评估").append(eval).append("期 ----------\n");
        sb.append(String.format(Locale.ROOT,
                "%-8s %5s %5s %5s | %5s %5s %5s %5s %5s %5s | %5s %5s %5s %5s %5s | %s%n",
                "策略", "位1", "位3", "位7", "直10", "复4", "复5", "邻号", "爆30", "自选",
                "500", "爆500", "250", "七码", "胆", "后半直选 复5/爆30/自选  后半500/七码/胆"));
        Stat best = null;
        Strategy bestSt = null;
        String bestMethod = "";
        int bestRobust = -1;
        for (Strategy st : Strategy.values()) {
            Stat s = evalStrategy(digits, st, n - eval - warm, n, halfCut);
            sb.append(String.format(Locale.ROOT,
                    "%-8s %4.0f%% %4.0f%% %4.0f%% | %4.1f%% %4.1f%% %4.1f%% %4.1f%% %4.1f%% %4.1f%% | %4.0f%% %5.0f%% %4.0f%% %4.0f%% %4.0f%% | 复5 %d/%d 爆 %d/%d 自 %d/%d  500 %d 七 %d 胆 %d%n",
                    st.name(),
                    pct(s.p1, s.n * 3), pct(s.p3, s.n * 3), pct(s.p7, s.n * 3),
                    pct(s.t10, s.n), pct(s.box4, s.n), pct(s.box5, s.n), pct(s.ham, s.n), pct(s.b30, s.n), pct(s.meta, s.n),
                    pct(s.p500, s.n), pct(s.b500, s.n), pct(s.p250, s.n), pct(s.dw, s.n), pct(s.dan, s.n),
                    s.box5b, s.h2, s.b30b, s.h2, s.metab, s.h2, s.p500b, s.dwb, s.danb));
            sb.append(String.format(Locale.ROOT,
                    "         双胆 %.0f%% 后半 %.0f%% | 七码覆盖10 %.1f%% 后半 %d/%d | 冷号10 %.1f%% 后半 %d/%d%n",
                    pct(s.shuang, s.n), pct(s.shuangB, s.h2),
                    pct(s.cover, s.n), s.coverB, s.h2,
                    pct(s.cold10, s.n), s.cold10b, s.h2));
            int[][] methods = {
                    {s.t10 - s.t10b, s.t10b, 0},
                    {s.box4 - s.box4b, s.box4b, 1},
                    {s.box5 - s.box5b, s.box5b, 2},
                    {s.ham - s.hamb, s.hamb, 3},
                    {s.b30 - s.b30b, s.b30b, 4},
                    {s.meta - s.metab, s.metab, 5}
            };
            String[] names = {"T10", "BOX4", "BOX5", "HAM", "B30", "META"};
            for (int i = 0; i < methods.length; i++) {
                int robust = Math.min(methods[i][0], methods[i][1]);
                boolean poolOk = s.p500b * 100 >= s.h2 * 47;
                boolean dwOk = s.dwb * 100 >= s.h2 * 32;
                boolean danOk = s.danb * 100 >= s.h2 * 64;
                if (!poolOk || !dwOk || !danOk) {
                    continue;
                }
                if (robust > bestRobust || (robust == bestRobust && methods[i][1] > (best == null ? -1 : secondOf(best, bestMethod)))) {
                    bestRobust = robust;
                    best = s;
                    bestSt = st;
                    bestMethod = names[i];
                }
            }
            System.out.println(name + " " + st + " 完成 直10=" + s.t10 + "/" + s.n + " 复5=" + s.box5 + " 爆30=" + s.b30);
        }
        sb.append("锁定建议: ").append(bestSt).append(" / ").append(bestMethod)
                .append(" 稳健直选=").append(bestRobust)
                .append(" 后半500=").append(best == null ? 0 : best.p500b)
                .append(" 后半爆500=").append(best == null ? 0 : best.b500b)
                .append(" 组选直10=").append(best == null ? 0 : best.g10)
                .append(" 组选复5=").append(best == null ? 0 : best.gBox)
                .append('\n');
    }

    private static int secondOf(Stat s, String method) {
        return switch (method) {
            case "T10" -> s.t10b;
            case "BOX4" -> s.box4b;
            case "BOX5" -> s.box5b;
            case "HAM" -> s.hamb;
            case "B30" -> s.b30b;
            default -> s.metab;
        };
    }

    private static double pct(int hit, int n) {
        return n <= 0 ? 0 : (100.0 * hit / n);
    }

    private static Stat evalStrategy(int[][] digits, Strategy st, int start, int n, int halfCut) {
        Stat s = new Stat();
        int[] rankAt = new int[n];
        Arrays.fill(rankAt, -1);
        int[] methodHits = new int[5];
        for (int t = start; t < n; t++) {
            Bundle b = buildBundle(digits, t, st, rankAt);
            int id = code(digits[t]);
            int rank = indexOf(b.order, id);
            rankAt[t] = rank;
            boolean[] hitM = new boolean[5];
            hitM[0] = has(b.box5, id);
            hitM[1] = has(b.box4, id);
            hitM[2] = has(b.t10, id);
            hitM[3] = has(b.hamPicks, id);
            hitM[4] = has(b.b30, id);
            int metaBest = 0;
            for (int m = 1; m < 5; m++) {
                if (methodHits[m] > methodHits[metaBest]) {
                    metaBest = m;
                }
            }
            boolean metaHit = hitM[metaBest];
            if (t >= n - (n - halfCut) * 2 && t >= start + 40) {
                // counted below via halfCut; warmup is start..start+40 which is outside eval
            }
            boolean count = t >= halfCut - (halfCut - (n - (n - halfCut) * 2)) && t >= n - (n - (halfCut - (n - halfCut)));
            int evalStart = n - (n - halfCut) * 2;
            count = t >= evalStart;
            if (!count) {
                for (int m = 0; m < 5; m++) {
                    if (hitM[m]) {
                        methodHits[m]++;
                    }
                }
                continue;
            }
            boolean second = t >= halfCut;
            s.n++;
            if (second) {
                s.h2++;
            }
            if (hitM[2]) {
                s.t10++;
                if (second) {
                    s.t10b++;
                }
            }
            if (hitM[1]) {
                s.box4++;
                if (second) {
                    s.box4b++;
                }
            }
            if (hitM[0]) {
                s.box5++;
                if (second) {
                    s.box5b++;
                }
                if (groupHit(b.box5, id)) {
                    s.gBox++;
                }
            }
            if (hitM[3]) {
                s.ham++;
                if (second) {
                    s.hamb++;
                }
            }
            if (hitM[4]) {
                s.b30++;
                if (second) {
                    s.b30b++;
                }
            }
            if (metaHit) {
                s.meta++;
                if (second) {
                    s.metab++;
                }
            }
            int[] cover = latin7(b.digit, code(digits[t - 1]));
            if (has(cover, id)) {
                s.cover++;
                if (second) {
                    s.coverB++;
                }
            }
            if (has(coldTickets(digits, t), id)) {
                s.cold10++;
                if (second) {
                    s.cold10b++;
                }
            }
            if (groupHit(b.t10, id)) {
                s.g10++;
            }
            if (rank < 500) {
                s.p500++;
                if (second) {
                    s.p500b++;
                }
            }
            int lo500 = bestStart(rankAt, Math.max(0, t - 40), t, 500, 50);
            if (rank >= lo500 && rank < lo500 + 500) {
                s.b500++;
                if (second) {
                    s.b500b++;
                }
            }
            if (rank < 250) {
                s.p250++;
            }
            boolean d1 = false;
            boolean d3 = false;
            boolean d7 = true;
            boolean any3 = false;
            for (int p = 0; p < 3; p++) {
                boolean h1 = posHit(b.digit[p], digits[t][p], 1);
                boolean h3 = posHit(b.digit[p], digits[t][p], 3);
                boolean h7 = posHit(b.digit[p], digits[t][p], 7);
                if (h1) {
                    s.p1++;
                    d1 = true;
                }
                if (h3) {
                    s.p3++;
                    any3 = true;
                }
                if (h7) {
                    s.p7++;
                } else {
                    d7 = false;
                }
            }
            if (d7) {
                s.dw++;
                if (second) {
                    s.dwb++;
                }
            }
            if (any3) {
                s.dan++;
                if (second) {
                    s.danb++;
                }
            }
            int[][] pairs = shuang(b.digit, digits, t);
            boolean[] pr = drawSet(digits[t]);
            for (int[] pair : pairs) {
                if (pr[pair[0]] && pr[pair[1]]) {
                    s.shuang++;
                    if (second) {
                        s.shuangB++;
                    }
                    break;
                }
            }
            for (int m = 0; m < 5; m++) {
                if (hitM[m]) {
                    methodHits[m]++;
                }
            }
            if (d1) {
                // touch to keep the flag read for future tie-breaks
            }
        }
        return s;
    }

    private static int[][] loadGame(boolean is3d) {
        return loadGame(is3d, false);
    }

    private static int[][] loadGame(boolean is3d, boolean localOnly) {
        if (localOnly) {
            String xlsxOnly = is3d ? "D:/彩票/3D.xlsx" : "D:/彩票/排列三.xlsx";
            int[][] sheet = parseXlsx(Path.of(xlsxOnly));
            System.out.println("本地 " + xlsxOnly + " 期数=" + sheet.length);
            return sheet;
        }
        String url = is3d ? "http://data.17500.cn/3d_asc.txt" : "http://data.17500.cn/pl3_asc.txt";
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "Mozilla/5.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 400) {
                int[][] online = parseAsc(decode(resp.body()));
                if (online.length > 500) {
                    System.out.println("在线 " + url + " 期数=" + online.length);
                    return online;
                }
            }
        } catch (Exception e) {
            System.out.println("在线失败 " + url + ": " + e.getMessage());
        }
        Path asc = Path.of(is3d ? "reports/3d_asc.txt" : "reports/pl3_asc.txt");
        if (Files.exists(asc)) {
            try {
                int[][] file = parseAsc(Files.readString(asc));
                if (file.length > 500) {
                    System.out.println("文本 " + asc + " 期数=" + file.length);
                    return file;
                }
            } catch (Exception e) {
                System.out.println("文本失败 " + asc + ": " + e.getMessage());
            }
        }
        String xlsx = is3d ? "D:/彩票/3D.xlsx" : "D:/彩票/排列三.xlsx";
        int[][] local = parseXlsx(Path.of(xlsx));
        System.out.println("本地 " + xlsx + " 期数=" + local.length);
        return local;
    }

    private static String decode(byte[] raw) {
        String utf = new String(raw, StandardCharsets.UTF_8);
        if (utf.indexOf('\uFFFD') >= 0) {
            return new String(raw, Charset.forName("GBK"));
        }
        return utf;
    }

    private static int[][] parseAsc(String text) {
        List<int[]> rows = new ArrayList<>();
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.contains("期号")) {
                continue;
            }
            String[] tokens = line.split("[\\s,\\t]+");
            int issue = -1;
            for (int i = 0; i < tokens.length; i++) {
                if (tokens[i].matches("\\d{5,8}")) {
                    issue = i;
                    break;
                }
            }
            if (issue < 0 || issue + 4 >= tokens.length) {
                continue;
            }
            String d1 = tokens[issue + 2];
            String d2 = tokens[issue + 3];
            String d3 = tokens[issue + 4];
            if (d1.length() != 1 || d2.length() != 1 || d3.length() != 1) {
                if (d1.matches("\\d{3}")) {
                    d2 = d1.substring(1, 2);
                    d3 = d1.substring(2, 3);
                    d1 = d1.substring(0, 1);
                } else {
                    continue;
                }
            }
            rows.add(new int[]{d1.charAt(0) - '0', d2.charAt(0) - '0', d3.charAt(0) - '0'});
        }
        int[][] out = new int[rows.size()][3];
        for (int i = 0; i < rows.size(); i++) {
            out[i] = rows.get(i);
        }
        return out;
    }

    private static int[][] parseXlsx(Path path) {
        List<String> cells = new ArrayList<>();
        try (ZipFile zip = new ZipFile(path.toFile())) {
            var entry = zip.getEntry("xl/worksheets/sheet1.xml");
            try (InputStream in = zip.getInputStream(entry)) {
                String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                Matcher m = Pattern.compile("<t>([^<]*)</t>").matcher(xml);
                while (m.find()) {
                    cells.add(m.group(1));
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取失败 " + path + ": " + e.getMessage(), e);
        }
        List<int[]> rows = new ArrayList<>();
        for (int i = 0; i + 3 < cells.size(); i += 4) {
            String a = cells.get(i + 1);
            String b = cells.get(i + 2);
            String c = cells.get(i + 3);
            if (a.length() == 1 && b.length() == 1 && c.length() == 1
                    && Character.isDigit(a.charAt(0)) && Character.isDigit(b.charAt(0)) && Character.isDigit(c.charAt(0))) {
                rows.add(new int[]{a.charAt(0) - '0', b.charAt(0) - '0', c.charAt(0) - '0'});
            }
        }
        int[][] out = new int[rows.size()][3];
        for (int i = 0; i < rows.size(); i++) {
            out[i] = rows.get(i);
        }
        return out;
    }

    /**
     * 参考乐彩、500 公开缩水：和值贴近期均值，跨度留在给定区间，全奇全偶全大全小在近期不占多数时降权，
     * 012 路贴近每位最近的热路，并给上期重号、邻号、和尾对码加分。不写入具体开奖号。
     * spec：热窗、和值带宽、跨度下限、跨度上限、杀极端、避开上期原号、是否锁最热的一位。
     */
    private static int[] expertPool(int[][] digits, int end, int hotWindow, int sumBand,
                                    int spanLo, int spanHi, boolean killExtreme, boolean skipRepeat, boolean lockHot) {
        if (end < 8) {
            return new int[0];
        }
        int from = Math.max(0, end - Math.max(8, hotWindow));
        double[][] pos = new double[3][10];
        int[][] road = new int[3][3];
        int sum = 0;
        int cnt = 0;
        int extParity = 0;
        int extSize = 0;
        int recent = 0;
        for (int t = from; t < end; t++) {
            double w = Math.pow(0.9, end - 1 - t);
            int a = digits[t][0];
            int b = digits[t][1];
            int c = digits[t][2];
            pos[0][a] += w;
            pos[1][b] += w;
            pos[2][c] += w;
            road[0][a % 3]++;
            road[1][b % 3]++;
            road[2][c % 3]++;
            sum += a + b + c;
            cnt++;
            if (t >= end - 10) {
                recent++;
                int odd = a % 2 + b % 2 + c % 2;
                if (odd == 0 || odd == 3) {
                    extParity++;
                }
                int big = (a >= 5 ? 1 : 0) + (b >= 5 ? 1 : 0) + (c >= 5 ? 1 : 0);
                if (big == 0 || big == 3) {
                    extSize++;
                }
            }
        }
        double target = cnt == 0 ? 13.5 : sum / (double) cnt;
        boolean banParity = killExtreme && recent > 0 && extParity * 2 < recent;
        boolean banSize = killExtreme && recent > 0 && extSize * 2 < recent;
        int last = end > 0 ? code(digits[end - 1]) : -1;
        int pair = -1;
        boolean[] touch = new boolean[10];
        if (last >= 0) {
            int a = last / 100;
            int b = (last / 10) % 10;
            int c = last % 10;
            pair = (a + b + c + 5) % 10;
            int[] near = {a, b, c, (a + 1) % 10, (a + 9) % 10, (b + 1) % 10, (b + 9) % 10,
                    (c + 1) % 10, (c + 9) % 10, pair};
            for (int d : near) {
                touch[d] = true;
            }
        }
        int[] hotRoad = new int[3];
        int[] lockDigit = {-1, -1, -1};
        int lockPos = -1;
        double lockMargin = 0;
        for (int p = 0; p < 3; p++) {
            int roadPick = 0;
            for (int r = 1; r < 3; r++) {
                if (road[p][r] > road[p][roadPick]) {
                    roadPick = r;
                }
            }
            hotRoad[p] = roadPick;
            int top = 0;
            for (int d = 1; d < 10; d++) {
                if (pos[p][d] > pos[p][top]) {
                    top = d;
                }
            }
            lockDigit[p] = top;
            int second = top == 0 ? 1 : 0;
            for (int d = 0; d < 10; d++) {
                if (d != top && pos[p][d] > pos[p][second]) {
                    second = d;
                }
            }
            double margin = pos[p][top] - pos[p][second];
            if (margin > lockMargin) {
                lockMargin = margin;
                lockPos = p;
            }
        }
        int[] ids = new int[48];
        double[] scores = new double[48];
        int n = 0;
        for (int id = 0; id < 1000; id++) {
            if (skipRepeat && id == last) {
                continue;
            }
            int a = id / 100;
            int b = (id / 10) % 10;
            int c = id % 10;
            if (lockHot && lockPos >= 0) {
                int digit = lockPos == 0 ? a : lockPos == 1 ? b : c;
                if (digit != lockDigit[lockPos]) {
                    continue;
                }
            }
            int s = a + b + c;
            if (Math.abs(s - target) > sumBand) {
                continue;
            }
            int span = Math.max(a, Math.max(b, c)) - Math.min(a, Math.min(b, c));
            if (span < spanLo || span > spanHi) {
                continue;
            }
            int odd = a % 2 + b % 2 + c % 2;
            if (banParity && (odd == 0 || odd == 3)) {
                continue;
            }
            int big = (a >= 5 ? 1 : 0) + (b >= 5 ? 1 : 0) + (c >= 5 ? 1 : 0);
            if (banSize && (big == 0 || big == 3)) {
                continue;
            }
            double sc = pos[0][a] + pos[1][b] + pos[2][c] - Math.abs(s - target) * 0.05;
            if (a % 3 == hotRoad[0]) {
                sc += 0.15;
            }
            if (b % 3 == hotRoad[1]) {
                sc += 0.15;
            }
            if (c % 3 == hotRoad[2]) {
                sc += 0.15;
            }
            if (touch[a] || touch[b] || touch[c]) {
                sc += 0.25;
            }
            if (pair >= 0 && (a == pair || b == pair || c == pair)) {
                sc += 0.2;
            }
            n = consider(ids, scores, n, ids.length, id, sc);
        }
        return Arrays.copyOf(ids, n);
    }

    /** 补票前 keep 注换成核心里没有的候选，剩下仍用原来的补法。候选不够时用原补法补满。 */
    private static int[] reserveExtra(int[] core, int[] preferred, int[] extra, int keep) {
        int[] out = new int[5];
        boolean[] used = new boolean[1000];
        if (core != null) {
            for (int id : core) {
                if (id >= 0 && id < 1000) {
                    used[id] = true;
                }
            }
        }
        int taken = 0;
        int f = 0;
        if (preferred != null) {
            for (int id : preferred) {
                if (taken >= keep || f >= out.length) {
                    break;
                }
                int before = f;
                f = addPlain(out, used, f, id);
                if (f > before) {
                    taken++;
                }
            }
        }
        if (extra != null) {
            for (int id : extra) {
                if (f >= out.length) {
                    break;
                }
                f = addPlain(out, used, f, id);
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 15 注之外的补票。0 原池后5，1 第二序，2 去掉定位平移，3 平移反向，4 按分不贴上期，5 冷号跳跃，6 按近8期失手切换。 */
    private static int[] extraFive(int[][] digits, int end, boolean pl3, TenRule rule, int[] core, int kind) {
        int mode = kind;
        if (kind == 6) {
            mode = dynamicExtraMode(digits, end, pl3, rule);
        }
        int[] raw = switch (mode) {
            case 1 -> secondExtras(core, end > 0 ? code(digits[end - 1]) : -1);
            case 2 -> altExtras(digits, end, pl3, rule, core, -1, 0, rule.cut);
            case 3 -> rule.pos < 0 ? secondExtras(core, end > 0 ? code(digits[end - 1]) : -1)
                    : altExtras(digits, end, pl3, rule, core, rule.pos, -rule.delta, rule.cut);
            case 4 -> altExtras(digits, end, pl3, rule, core, rule.pos, rule.delta, 1);
            case 5 -> coldExtras(digits, end, core);
            case 7 -> stepOut(digits, end, pl3, rule, core, 0);
            case 8 -> stepOut(digits, end, pl3, rule, core, 1);
            case 9 -> stepOut(digits, end, pl3, rule, core, 2);
            case 10 -> recentHotExtras(digits, end, core);
            case 11 -> outsideHot(digits, end, core);
            case 12 -> sumGapExtras(digits, end, rule, core);
            case 13 -> diverseExtras(digits, end, pl3, rule, core);
            default -> tailExtras(digits, end, pl3, rule, core);
        };
        return takeNew(core, raw, 5);
    }

    /** 近 30 期里，哪种补法新增的直选最多，本期就用哪种。直选相同留新规则原来的补法。 */
    private static int dynamicExtraMode(int[][] digits, int end, boolean pl3, TenRule rule) {
        int[] modes = {1, 4, 5, 9, 12, 0};
        int from = Math.max(40, end - 30);
        int[] hit = new int[13];
        for (int t = from; t < end; t++) {
            int[] core = clipTo(tenTickets(digits, t, pl3, rule), 15);
            int id = code(digits[t]);
            if (has(core, id)) {
                continue;
            }
            for (int mode : modes) {
                int[] extra = extraFive(digits, t, pl3, rule, core, mode);
                if (has(extra, id)) {
                    hit[mode]++;
                }
            }
        }
        int best = supplementMode(pl3, rule);
        for (int mode : modes) {
            if (hit[mode] > hit[best]) {
                best = mode;
            }
        }
        return best;
    }

    private static int[] tailExtras(int[][] digits, int end, boolean pl3, TenRule rule, int[] core) {
        return takeNew(core, tenTickets(digits, end, pl3, rule), 5);
    }

    private static int[] altExtras(int[][] digits, int end, boolean pl3, TenRule rule, int[] core,
                                   int pos, int delta, int cut) {
        TenRule alt = copyRule(rule, pos, delta, 0);
        alt.cut = cut;
        alt.decay = rule.decay;
        alt.keep = rule.keep;
        return takeNew(core, tenTickets(digits, end, pl3, alt), 8);
    }

    private static int[] secondExtras(int[] core, int lastId) {
        int[] out = new int[12];
        boolean[] used = new boolean[1000];
        if (core != null) {
            for (int id : core) {
                if (id >= 0) {
                    used[id] = true;
                }
            }
        }
        int f = 0;
        if (core != null) {
            for (int id : core) {
                int alone = 0;
                for (int other : core) {
                    if (groupKey(other) == groupKey(id)) {
                        alone++;
                    }
                }
                if (alone != 1) {
                    continue;
                }
                int pick = -1;
                int best = 99;
                for (int perm : allPerms(id)) {
                    if (perm == id || used[perm]) {
                        continue;
                    }
                    int ham = lastId < 0 ? 0 : posHamming(perm, lastId);
                    if (ham == 0) {
                        continue;
                    }
                    if (ham < best) {
                        best = ham;
                        pick = perm;
                    }
                }
                if (pick >= 0 && f < out.length) {
                    used[pick] = true;
                    out[f++] = pick;
                }
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] coldExtras(int[][] digits, int end, int[] core) {
        int last = end > 0 ? code(digits[end - 1]) : -1;
        int[][] om = new int[3][];
        double[][] omScore = new double[3][10];
        for (int p = 0; p < 3; p++) {
            om[p] = omission(digits, end, p);
            for (int x = 0; x < 10; x++) {
                omScore[p][x] = om[p][x];
            }
        }
        int[][] dig = new int[3][];
        for (int p = 0; p < 3; p++) {
            dig[p] = topK(omScore[p], 4);
        }
        int nAll = dig[0].length * dig[1].length * dig[2].length;
        int[] ids = new int[nAll];
        double[] scores = new double[nAll];
        int n = 0;
        for (int x : dig[0]) {
            for (int y : dig[1]) {
                for (int z : dig[2]) {
                    int id = x * 100 + y * 10 + z;
                    if (last >= 0 && posHamming(id, last) < 2) {
                        continue;
                    }
                    ids[n] = id;
                    scores[n] = om[0][x] + om[1][y] + om[2][z];
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int cmp = Double.compare(scores[j], scores[i]);
            return cmp != 0 ? cmp : Integer.compare(ids[i], ids[j]);
        });
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = ids[ord[i]];
        }
        return out;
    }

    private static int[] takeNew(int[] core, int[] raw, int keep) {
        int[] out = new int[keep];
        boolean[] used = new boolean[1000];
        if (core != null) {
            for (int id : core) {
                if (id >= 0 && id < 1000) {
                    used[id] = true;
                }
            }
        }
        int f = 0;
        if (raw != null) {
            for (int id : raw) {
                if (f >= keep) {
                    break;
                }
                f = addPlain(out, used, f, id);
            }
        }
        return Arrays.copyOf(out, f);
    }

    /**
     * 近 8 期出现过、前 15 注却没有的数字，按最近一次出现的位置补进后 5 注。
     * 另外两位用近 10 期出现最多的两个号。每个漏掉的数字先各补一注，再轮流补。
     * 没有这种数字时原票不动。
     */
    private static int[] coverDroppedDigits(int[][] digits, int end, int[] bets) {
        if (bets == null || bets.length == 0 || end < SHORT_RECENT) {
            return bets;
        }
        int[] core = clipTo(bets, TREND_OUT);
        boolean[] onTicket = new boolean[10];
        for (int id : core) {
            if (id < 0 || id > 999) {
                continue;
            }
            onTicket[id / 100] = true;
            onTicket[(id / 10) % 10] = true;
            onTicket[id % 10] = true;
        }
        int[] lastPos = new int[10];
        int[] lastAt = new int[10];
        Arrays.fill(lastAt, -1);
        int from = Math.max(0, end - SHORT_RECENT);
        for (int t = from; t < end; t++) {
            for (int p = 0; p < 3; p++) {
                int d = digits[t][p];
                lastPos[d] = p;
                lastAt[d] = t;
            }
        }
        int[] missing = new int[10];
        int m = 0;
        for (int d = 0; d < 10; d++) {
            if (lastAt[d] >= 0 && !onTicket[d]) {
                missing[m++] = d;
            }
        }
        if (m == 0) {
            return bets;
        }
        for (int i = 0; i < m; i++) {
            for (int j = i + 1; j < m; j++) {
                if (lastAt[missing[j]] > lastAt[missing[i]]) {
                    int swap = missing[i];
                    missing[i] = missing[j];
                    missing[j] = swap;
                }
            }
        }
        int[][] hot = new int[3][2];
        int hotFrom = Math.max(0, end - 10);
        for (int p = 0; p < 3; p++) {
            int[] cnt = new int[10];
            for (int t = hotFrom; t < end; t++) {
                cnt[digits[t][p]]++;
            }
            int h1 = 0;
            int h2 = 1;
            if (cnt[h2] > cnt[h1]) {
                h1 = 1;
                h2 = 0;
            }
            for (int d = 2; d < 10; d++) {
                if (cnt[d] > cnt[h1]) {
                    h2 = h1;
                    h1 = d;
                } else if (d != h1 && cnt[d] > cnt[h2]) {
                    h2 = d;
                }
            }
            hot[p][0] = h1;
            hot[p][1] = h2;
        }
        int[][] lists = new int[m][];
        int widest = 0;
        for (int i = 0; i < m; i++) {
            int d = missing[i];
            int pos = lastPos[d];
            int[] xs = pos == 0 ? new int[]{d} : hot[0];
            int[] ys = pos == 1 ? new int[]{d} : hot[1];
            int[] zs = pos == 2 ? new int[]{d} : hot[2];
            int[] row = new int[xs.length * ys.length * zs.length];
            int n = 0;
            for (int x : xs) {
                for (int y : ys) {
                    for (int z : zs) {
                        row[n++] = x * 100 + y * 10 + z;
                    }
                }
            }
            lists[i] = row;
            if (n > widest) {
                widest = n;
            }
        }
        int[] pool = new int[m * Math.max(1, widest)];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int round = 0; round < widest; round++) {
            for (int i = 0; i < m; i++) {
                if (round < lists[i].length) {
                    f = addPlain(pool, used, f, lists[i][round]);
                }
            }
        }
        int[] extra = takeNew(core, Arrays.copyOf(pool, f), 5);
        if (extra.length < 5) {
            int[] padded = new int[5];
            boolean[] seen = new boolean[1000];
            for (int id : core) {
                if (id >= 0 && id < 1000) {
                    seen[id] = true;
                }
            }
            int n = 0;
            for (int id : extra) {
                n = addPlain(padded, seen, n, id);
            }
            for (int i = Math.min(TREND_OUT, bets.length); i < bets.length && n < 5; i++) {
                n = addPlain(padded, seen, n, bets[i]);
            }
            extra = Arrays.copyOf(padded, n);
        }
        if (extra.length == 0) {
            return bets;
        }
        return joinBets(core, extra);
    }

    /**
     * 在已经发出的 20 注后面补到 30 注。已有的号不换。
     * 先补近 8 期某个数字没有落在它最近一次出现的位置上的号，再补上期每位 ±1。
     */
    private static int[] extendShort(int[][] digits, int end, int[] bets) {
        if (bets == null || bets.length == 0 || end < SHORT_RECENT) {
            return bets;
        }
        int need = SHORT_OUT - bets.length;
        if (need <= 0) {
            return bets.length == SHORT_OUT ? bets : Arrays.copyOf(bets, SHORT_OUT);
        }
        boolean[][] at = new boolean[3][10];
        for (int id : bets) {
            if (id < 0 || id > 999) {
                continue;
            }
            at[0][id / 100] = true;
            at[1][(id / 10) % 10] = true;
            at[2][id % 10] = true;
        }
        int[] lastPos = new int[10];
        int[] lastAt = new int[10];
        Arrays.fill(lastAt, -1);
        int from = Math.max(0, end - SHORT_RECENT);
        for (int t = from; t < end; t++) {
            for (int p = 0; p < 3; p++) {
                int d = digits[t][p];
                lastPos[d] = p;
                lastAt[d] = t;
            }
        }
        int[] focus = new int[10];
        int fc = 0;
        for (int d = 0; d < 10; d++) {
            if (lastAt[d] >= 0 && !at[lastPos[d]][d]) {
                focus[fc++] = d;
            }
        }
        for (int i = 0; i < fc; i++) {
            for (int j = i + 1; j < fc; j++) {
                if (lastAt[focus[j]] > lastAt[focus[i]]) {
                    int swap = focus[i];
                    focus[i] = focus[j];
                    focus[j] = swap;
                }
            }
        }
        int[][] hot = topTwo(digits, end, 10);
        int[] pool = new int[160];
        boolean[] used = new boolean[1000];
        int f = 0;
        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < fc; i++) {
                int d = focus[i];
                int pos = lastPos[d];
                int otherA = hot[pos == 0 ? 1 : 0][round % 2];
                int otherB = hot[pos == 2 ? 1 : 2][round / 2];
                int id = placeDigit(pos, d, otherA, otherB);
                f = addPlain(pool, used, f, id);
            }
        }
        for (int i = 0; i < fc; i++) {
            int d = focus[i];
            int skip = lastPos[d];
            for (int pos = 0; pos < 3; pos++) {
                if (pos == skip || at[pos][d]) {
                    continue;
                }
                int otherA = hot[pos == 0 ? 1 : 0][0];
                int otherB = hot[pos == 2 ? 1 : 2][0];
                f = addPlain(pool, used, f, placeDigit(pos, d, otherA, otherB));
            }
        }
        if (end > 0) {
            int last = code(digits[end - 1]);
            int h = last / 100;
            int t = (last / 10) % 10;
            int u = last % 10;
            for (int delta : new int[]{-1, 1}) {
                f = addPlain(pool, used, f, ((h + delta + 10) % 10) * 100 + t * 10 + u);
                f = addPlain(pool, used, f, h * 100 + ((t + delta + 10) % 10) * 10 + u);
                f = addPlain(pool, used, f, h * 100 + t * 10 + ((u + delta + 10) % 10));
            }
            for (int d = 0; d < 10; d++) {
                f = addPlain(pool, used, f, d * 100 + t * 10 + u);
                f = addPlain(pool, used, f, h * 100 + d * 10 + u);
                f = addPlain(pool, used, f, h * 100 + t * 10 + d);
            }
        }
        int[] extra = takeNew(bets, Arrays.copyOf(pool, f), need);
        if (extra.length == 0) {
            return bets;
        }
        return joinBets(bets, extra, SHORT_OUT);
    }

    private static int placeDigit(int pos, int digit, int otherA, int otherB) {
        int h;
        int t;
        int u;
        if (pos == 0) {
            h = digit;
            t = otherA;
            u = otherB;
        } else if (pos == 1) {
            h = otherA;
            t = digit;
            u = otherB;
        } else {
            h = otherA;
            t = otherB;
            u = digit;
        }
        return h * 100 + t * 10 + u;
    }

    private static int[][] topTwo(int[][] digits, int end, int window) {
        int[][] hot = new int[3][2];
        int from = Math.max(0, end - window);
        for (int p = 0; p < 3; p++) {
            int[] cnt = new int[10];
            for (int t = from; t < end; t++) {
                cnt[digits[t][p]]++;
            }
            int h1 = 0;
            int h2 = 1;
            if (cnt[h2] > cnt[h1]) {
                h1 = 1;
                h2 = 0;
            }
            for (int d = 2; d < 10; d++) {
                if (cnt[d] > cnt[h1]) {
                    h2 = h1;
                    h1 = d;
                } else if (d != h1 && cnt[d] > cnt[h2]) {
                    h2 = d;
                }
            }
            hot[p][0] = h1;
            hot[p][1] = h2;
        }
        return hot;
    }

    private static int[] joinBets(int[] core, int[] extra) {
        return joinBets(core, extra, ISSUED_OUT);
    }

    private static int[] joinBets(int[] core, int[] extra, int limit) {
        int[] out = new int[limit];
        boolean[] used = new boolean[1000];
        int f = 0;
        if (core != null) {
            for (int id : core) {
                if (f >= limit) {
                    break;
                }
                f = addPlain(out, used, f, id);
            }
        }
        if (extra != null) {
            for (int id : extra) {
                if (f >= limit) {
                    break;
                }
                f = addPlain(out, used, f, id);
            }
        }
        return Arrays.copyOf(out, f);
    }

    /**
     * 在已经发出的 15 注上只改一位。0 改数字最少的那位，1 改近 8 期落在 15 注外面最多的那位，2 三位各外扩。
     * 新数字用这条规则自己的定位分，15 注里已经有的数字不再占这 5 注。
     */
    private static int[] stepOut(int[][] digits, int end, boolean pl3, TenRule rule, int[] core, int which) {
        double[][] score = alignedScore(digits, end, rule);
        boolean[][] in = digitsIn(core);
        int[] focus;
        if (which == 2) {
            focus = new int[]{0, 1, 2};
        } else if (which == 1) {
            focus = new int[]{recentMissPos(digits, end, pl3, rule, in)};
        } else {
            focus = new int[]{narrowPos(in)};
        }
        int slots = which == 2 ? 2 : 4;
        int[] ids = new int[160];
        double[] scores = new double[160];
        int n = 0;
        if (core == null) {
            return new int[0];
        }
        for (int pos : focus) {
            int[] next = nextDigits(score[pos], in[pos], slots);
            for (int id : core) {
                int[] d = {id / 100, (id / 10) % 10, id % 10};
                for (int nd : next) {
                    d[pos] = nd;
                    int nid = d[0] * 100 + d[1] * 10 + d[2];
                    double s = score[0][d[0]] + score[1][d[1]] + score[2][d[2]];
                    n = consider(ids, scores, n, ids.length, nid, s);
                }
            }
        }
        return Arrays.copyOf(ids, n);
    }

    private static int narrowPos(boolean[][] in) {
        int narrow = 0;
        int best = 99;
        for (int p = 0; p < 3; p++) {
            int n = 0;
            for (int d = 0; d < 10; d++) {
                if (in[p][d]) {
                    n++;
                }
            }
            if (n < best) {
                best = n;
                narrow = p;
            }
        }
        return narrow;
    }

    /** 近 8 期开奖里，15 注没覆盖到的定位。补票跟到最近实际开出、模型没跟上的那一位。 */
    private static int recentMissPos(int[][] digits, int end, boolean pl3, TenRule rule, boolean[][] current) {
        int[] miss = new int[3];
        int from = Math.max(40, end - 8);
        boolean any = false;
        for (int t = from; t < end; t++) {
            int[] past = clipTo(tenTickets(digits, t, pl3, rule), 15);
            int id = code(digits[t]);
            if (has(past, id)) {
                continue;
            }
            any = true;
            int[] d = {id / 100, (id / 10) % 10, id % 10};
            boolean[][] seen = digitsIn(past);
            for (int p = 0; p < 3; p++) {
                if (!seen[p][d[p]]) {
                    miss[p]++;
                }
            }
        }
        if (!any) {
            return narrowPos(current);
        }
        int pos = 0;
        for (int p = 1; p < 3; p++) {
            if (miss[p] > miss[pos]) {
                pos = p;
            }
        }
        return pos;
    }

    /** 定位分转到和已经发出的票同一侧。规则若把十位减 1，分数也跟着移到减完之后的数字上。 */
    private static double[][] alignedScore(int[][] digits, int end, TenRule rule) {
        int kind = rule.kind == 3 ? 3 : 2;
        TenRule hot = new TenRule(kind, rule.window, rule.a, rule.b, rule.c);
        hot.decay = rule.decay;
        double[][] raw = boxPos(digits, end, hot);
        if (rule.pos < 0 || rule.delta == 0) {
            return raw;
        }
        double[][] out = new double[3][10];
        for (int p = 0; p < 3; p++) {
            for (int d = 0; d < 10; d++) {
                int src = p == rule.pos ? Math.floorMod(d - rule.delta, 10) : d;
                out[p][d] = raw[p][src];
            }
        }
        return out;
    }

    private static boolean[][] digitsIn(int[] core) {
        boolean[][] in = new boolean[3][10];
        if (core == null) {
            return in;
        }
        for (int id : core) {
            if (id < 0) {
                continue;
            }
            in[0][id / 100] = true;
            in[1][(id / 10) % 10] = true;
            in[2][id % 10] = true;
        }
        return in;
    }

    private static int[] nextDigits(double[] score, boolean[] used, int n) {
        Integer[] ord = new Integer[10];
        for (int i = 0; i < 10; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (a, b) -> {
            int c = Double.compare(score[b], score[a]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        int[] out = new int[n];
        int f = 0;
        for (int d : ord) {
            if (used[d]) {
                continue;
            }
            out[f++] = d;
            if (f >= n) {
                break;
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 近 8 期开奖的定位热号，组成 15 注里没有的号。长窗贴偏时，用这段实际开奖把票拉回来。 */
    private static int[] recentHotExtras(int[][] digits, int end, int[] core) {
        double[][] pos = new double[3][10];
        int from = Math.max(0, end - 8);
        int len = end - from;
        for (int i = 0; i < len; i++) {
            double wgt = Math.pow(0.85, len - 1 - i);
            int t = from + i;
            for (int p = 0; p < 3; p++) {
                pos[p][digits[t][p]] += wgt;
            }
        }
        int[] a = topK(pos[0], 3);
        int[] b = topK(pos[1], 3);
        int[] c = topK(pos[2], 3);
        int[] ids = new int[27];
        double[] scores = new double[27];
        int n = 0;
        int last = end > 0 ? code(digits[end - 1]) : -1;
        for (int x : a) {
            for (int y : b) {
                for (int z : c) {
                    int id = x * 100 + y * 10 + z;
                    if (id == last) {
                        continue;
                    }
                    ids[n] = id;
                    scores[n] = pos[0][x] + pos[1][y] + pos[2][z];
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int cmp = Double.compare(scores[j], scores[i]);
            return cmp != 0 ? cmp : Integer.compare(ids[i], ids[j]);
        });
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = ids[ord[i]];
        }
        return out;
    }

    /** 近 10 期开出、但 15 注这位没有的数字。模型还停在旧热号上时，补票改跟这段新开的数字。 */
    private static int[] outsideHot(int[][] digits, int end, int[] core) {
        boolean[][] in = digitsIn(core);
        double[][] pos = new double[3][10];
        int from = Math.max(0, end - 10);
        int len = Math.max(1, end - from);
        for (int i = 0; i < len; i++) {
            double wgt = Math.pow(0.8, len - 1 - i);
            int t = from + i;
            for (int p = 0; p < 3; p++) {
                pos[p][digits[t][p]] += wgt;
            }
        }
        int[][] dig = new int[3][];
        for (int p = 0; p < 3; p++) {
            boolean[] banned = in[p];
            int[] next = nextDigits(pos[p], banned, 3);
            if (next.length == 0) {
                next = nextDigits(pos[p], new boolean[10], 3);
            }
            dig[p] = next;
        }
        return rankCross(dig, pos, end > 0 ? code(digits[end - 1]) : -1);
    }

    /** 15 注的和值挤在一起，而最近开奖的和值在另一段时，补票贴最近开奖的和值，并且至少两位不同于上期。 */
    private static int[] sumGapExtras(int[][] digits, int end, TenRule rule, int[] core) {
        int from = Math.max(0, end - 8);
        int sum = 0;
        int n = 0;
        for (int t = from; t < end; t++) {
            int id = code(digits[t]);
            sum += id / 100 + (id / 10) % 10 + id % 10;
            n++;
        }
        int target = n == 0 ? 13 : Math.round(sum / (float) n);
        double[][] score = alignedScore(digits, end, rule);
        int last = end > 0 ? code(digits[end - 1]) : -1;
        int[] ids = new int[80];
        double[] scores = new double[80];
        int f = 0;
        for (int p = 0; p < 3; p++) {
            int[] dig = nextDigits(score[p], new boolean[10], 6);
            int p0 = dig.length > 0 ? dig[0] : 0;
            int p1 = dig.length > 1 ? dig[1] : p0;
            int p2 = dig.length > 2 ? dig[2] : p1;
            int[] use = p == 0 ? new int[]{p2, p0, p1} : p == 1 ? new int[]{p0, p2, p1} : new int[]{p0, p1, p2};
            for (int a : use) {
                for (int b : use) {
                    for (int c : use) {
                        int id = a * 100 + b * 10 + c;
                        int s = a + b + c;
                        if (Math.abs(s - target) > 3) {
                            continue;
                        }
                        if (last >= 0 && posHamming(id, last) < 2) {
                            continue;
                        }
                        f = consider(ids, scores, f, ids.length, id, 100 - Math.abs(s - target) + score[0][a] + score[1][b] + score[2][c]);
                    }
                }
            }
        }
        return Arrays.copyOf(ids, f);
    }

    private static int[] diverseExtras(int[][] digits, int end, boolean pl3, TenRule rule, int[] core) {
        int[][] parts = {
                outsideHot(digits, end, core),
                stepOut(digits, end, pl3, rule, core, 1),
                coldExtras(digits, end, core),
                secondExtras(core, end > 0 ? code(digits[end - 1]) : -1),
                sumGapExtras(digits, end, rule, core)
        };
        int[] out = new int[5];
        boolean[] used = new boolean[1000];
        if (core != null) {
            for (int id : core) {
                if (id >= 0 && id < 1000) {
                    used[id] = true;
                }
            }
        }
        int f = 0;
        for (int[] part : parts) {
            if (part == null) {
                continue;
            }
            for (int id : part) {
                if (f >= 5) {
                    return Arrays.copyOf(out, f);
                }
                int before = f;
                f = addPlain(out, used, f, id);
                if (f > before) {
                    break;
                }
            }
        }
        return Arrays.copyOf(out, f);
    }

    private static int[] rankCross(int[][] dig, double[][] pos, int last) {
        int nAll = Math.max(1, dig[0].length) * Math.max(1, dig[1].length) * Math.max(1, dig[2].length);
        int[] ids = new int[nAll];
        double[] scores = new double[nAll];
        int n = 0;
        for (int x : dig[0]) {
            for (int y : dig[1]) {
                for (int z : dig[2]) {
                    int id = x * 100 + y * 10 + z;
                    if (id == last) {
                        continue;
                    }
                    ids[n] = id;
                    scores[n] = pos[0][x] + pos[1][y] + pos[2][z];
                    n++;
                }
            }
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            int cmp = Double.compare(scores[j], scores[i]);
            return cmp != 0 ? cmp : Integer.compare(ids[i], ids[j]);
        });
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = ids[ord[i]];
        }
        return out;
    }

    private static void probeDyn(StringBuilder sb, String name, int[][] digits, boolean pl3, TenRule rule) {
        sb.append("===== ").append(name).append(" =====\n");
        if (rule == null || digits == null) {
            sb.append("没有规则\n");
            return;
        }
        sb.append(rule.text()).append('\n');
        missShape(sb, digits, pl3, rule);
        dumpRecent(sb, digits, pl3, rule);
        String[] names = {"原池后5", "第二序", "去掉平移", "平移反向", "按分不贴", "冷号跳跃", "近8动态",
                "扩最窄位", "扩落空位", "三位外扩", "近8开奖热", "外号", "和值", "五路各1"};
        int n = digits.length;
        for (int span : new int[]{12, 20, 30, 100, 200}) {
            int from = Math.max(40, n - span);
            int[] coreZ = countSide(digits, from, n, pl3, rule, -1);
            sb.append(String.format(Locale.ROOT, "近%d 核心15 %d直%d组", span, coreZ[0], coreZ[1]));
            for (int kind = 0; kind < names.length; kind++) {
                int[] hit = countSide(digits, from, n, pl3, rule, kind);
                sb.append(String.format(Locale.ROOT, " | %s +%d直 +%d组", names[kind], hit[2], hit[3]));
            }
            sb.append('\n');
        }
        int from = Math.max(40, n - 12);
        sb.append("近12期 ");
        for (int t = from; t < n; t++) {
            int[] core = clipTo(tenTickets(digits, t, pl3, rule), 15);
            int id = code(digits[t]);
            char mark = has(core, id) ? '直' : groupHit(core, id) ? '组' : '.';
            int[] extra = extraFive(digits, t, pl3, rule, core, 6);
            if (mark != '直' && has(extra, id)) {
                mark = '补';
            } else if (mark == '.' && groupHit(extra, id)) {
                mark = '组';
            }
            sb.append(mark);
        }
        sb.append('\n');
    }

    /** 返回 核心直选、核心组选、新增直选、新增组选。kind 小于 0 时只数核心。 */
    private static int[] countSide(int[][] digits, int from, int end, boolean pl3, TenRule rule, int kind) {
        int zx = 0;
        int grp = 0;
        int addZ = 0;
        int addG = 0;
        for (int t = from; t < end; t++) {
            int[] core = clipTo(tenTickets(digits, t, pl3, rule), 15);
            int id = code(digits[t]);
            boolean direct = has(core, id);
            boolean group = groupHit(core, id);
            if (direct) {
                zx++;
            }
            if (group) {
                grp++;
            }
            if (kind < 0 || direct) {
                continue;
            }
            int[] extra = extraFive(digits, t, pl3, rule, core, kind);
            if (has(extra, id)) {
                addZ++;
                addG++;
            } else if (!group && groupHit(extra, id)) {
                addG++;
            }
        }
        return new int[]{zx, grp, addZ, addG};
    }

    /** 15 注没中时，开奖有几位落在这 15 注的数字里。两位在内说明只是窄位没放开。 */
    private static void missShape(StringBuilder sb, int[][] digits, boolean pl3, TenRule rule) {
        int n = digits.length;
        int from = Math.max(40, n - 30);
        int[] cover = new int[4];
        int[] outPos = new int[3];
        int miss = 0;
        int minHamSum = 0;
        for (int t = from; t < n; t++) {
            int[] core = clipTo(tenTickets(digits, t, pl3, rule), 15);
            int id = code(digits[t]);
            if (has(core, id)) {
                continue;
            }
            miss++;
            boolean[][] in = digitsIn(core);
            int[] d = {id / 100, (id / 10) % 10, id % 10};
            int nIn = 0;
            for (int p = 0; p < 3; p++) {
                if (in[p][d[p]]) {
                    nIn++;
                } else {
                    outPos[p]++;
                }
            }
            cover[nIn]++;
            int ham = 3;
            for (int bet : core) {
                ham = Math.min(ham, posHamming(bet, id));
            }
            minHamSum += ham;
        }
        int periods = n - from;
        sb.append(String.format(Locale.ROOT,
                "近%d 未中%d 覆盖0/1/2/3位=%d/%d/%d/%d 落空百十个=%d/%d/%d 最近票距离%.1f%n",
                periods, miss, cover[0], cover[1], cover[2], cover[3],
                outPos[0], outPos[1], outPos[2], miss == 0 ? 0 : minHamSum / (double) miss));
    }

    private static boolean[][] hotBox(double[][] pos, TenRule rule) {
        boolean[][] hot = new boolean[3][10];
        int[] take = {Math.min(10, rule.a), Math.min(10, rule.b), Math.min(10, rule.c)};
        for (int p = 0; p < 3; p++) {
            for (int d : topK(pos[p], Math.max(1, take[p]))) {
                hot[p][d] = true;
            }
        }
        return hot;
    }

    /** 补票前两注留给连续落选、仍在热号格子里的直选序，剩下的位置继续用原来的补法。 */
    private static int[] keepStickyGroups(int[][] digits, int end, boolean pl3, TenRule rule,
                                          int[] core, int[] extra, int keep) {
        int[] sticky = stickyGroupExtras(digits, end, pl3, rule, core);
        int[] out = new int[5];
        boolean[] used = new boolean[1000];
        if (core != null) {
            for (int id : core) {
                if (id >= 0 && id < 1000) {
                    used[id] = true;
                }
            }
        }
        int f = 0;
        for (int i = 0; i < sticky.length && i < keep && f < out.length; i++) {
            f = addPlain(out, used, f, sticky[i]);
        }
        if (extra != null) {
            for (int id : extra) {
                if (f >= out.length) {
                    break;
                }
                f = addPlain(out, used, f, id);
            }
        }
        return Arrays.copyOf(out, f);
    }

    /** 连续两期以上留在核心、这一期被近上期挤掉、三位仍在热号格子里的组，按定位分留直选序。 */
    private static int[] stickyGroupExtras(int[][] digits, int end, boolean pl3, TenRule rule, int[] core) {
        if (end < 42) {
            return new int[0];
        }
        int[] stay = new int[1000];
        int[] sample = new int[1000];
        Arrays.fill(sample, -1);
        for (int back = 1; back <= 3 && end - back >= 40; back++) {
            int[] prev = clipTo(tenTickets(digits, end - back, pl3, rule), 15);
            boolean[] seen = new boolean[1000];
            for (int id : prev) {
                if (id < 0 || id >= 1000) {
                    continue;
                }
                int g = groupKey(id);
                if (seen[g]) {
                    continue;
                }
                seen[g] = true;
                stay[g]++;
                if (sample[g] < 0) {
                    sample[g] = id;
                }
            }
        }
        boolean[] inCore = new boolean[1000];
        if (core != null) {
            for (int id : core) {
                if (id >= 0 && id < 1000) {
                    inCore[groupKey(id)] = true;
                }
            }
        }
        double[][] pos = boxPos(digits, end, rule);
        boolean[][] hot = hotBox(pos, rule);
        int[] ids = new int[32];
        int[] weight = new int[32];
        double[] scores = new double[32];
        int n = 0;
        for (int g = 0; g < 1000; g++) {
            if (stay[g] < 2 || inCore[g] || sample[g] < 0) {
                continue;
            }
            int best = bestHotOrder(sample[g], pos);
            int h = best / 100;
            int ten = (best / 10) % 10;
            int unit = best % 10;
            if (!hot[0][h] || !hot[1][ten] || !hot[2][unit]) {
                continue;
            }
            if (n >= ids.length) {
                break;
            }
            ids[n] = best;
            weight[n] = stay[g];
            scores[n] = seqScore(best, pos);
            n++;
        }
        Integer[] ord = new Integer[n];
        for (int i = 0; i < n; i++) {
            ord[i] = i;
        }
        Arrays.sort(ord, (i, j) -> {
            if (weight[i] != weight[j]) {
                return Integer.compare(weight[j], weight[i]);
            }
            int cmp = Double.compare(scores[j], scores[i]);
            return cmp != 0 ? cmp : Integer.compare(ids[i], ids[j]);
        });
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = ids[ord[i]];
        }
        return out;
    }

    private static int bestHotOrder(int id, double[][] pos) {
        int best = id;
        double bestS = seqScore(id, pos);
        for (int perm : allPerms(id)) {
            double s = seqScore(perm, pos);
            if (s > bestS || (s == bestS && perm < best)) {
                bestS = s;
                best = perm;
            }
        }
        return best;
    }

    private static void dumpRecent(StringBuilder sb, int[][] digits, boolean pl3, TenRule rule) {
        int n = digits.length;
        int from = Math.max(40, n - 10);
        for (int t = from; t < n; t++) {
            int[] core = clipTo(tenTickets(digits, t, pl3, rule), 15);
            int id = code(digits[t]);
            int nearest = core.length == 0 ? -1 : core[0];
            int ham = 9;
            for (int bet : core) {
                int h = posHamming(bet, id);
                if (h < ham) {
                    ham = h;
                    nearest = bet;
                }
            }
            int minSum = 99;
            int maxSum = 0;
            for (int bet : core) {
                int s = bet / 100 + (bet / 10) % 10 + bet % 10;
                minSum = Math.min(minSum, s);
                maxSum = Math.max(maxSum, s);
            }
            int drawSum = id / 100 + (id / 10) % 10 + id % 10;
            String mark = has(core, id) ? "直" : groupHit(core, id) ? "组" : "失";
            sb.append(String.format(Locale.ROOT, "  %s %03d 和%d 票和%d-%d 最近%03d 差%d%n",
                    mark, id, drawSum, minSum, maxSum, nearest, ham));
        }
    }
}
