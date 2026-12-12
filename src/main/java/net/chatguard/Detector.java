package net.chatguard;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bukkit'e bagimli olmayan algilama motoru.
 * Kufur: leet (s1kt1r), tekrarli harf (amkkkk), bosluklu/noktali yazim (s i k t i r), yildizli (s*ktir),
 * yazim hatasi (oruspu) ve Turkce karakter oynamalarini yakalar.
 * Reklam: IPv4, alan adi, link ve Discord daveti; "nokta/dot" ve (.) gibi gizlemeleri cozer.
 */
final class Detector {

    enum Type { PROFANITY, ADVERTISING }

    /** Yakalanan sonuc. match: eslesen kelime/adres, detail: yontem. */
    record Result(Type type, String match, String detail) { }

    static final class Settings {
        boolean profanity = true;
        boolean fuzzy = true;
        int fuzzyMinLength = 6;
        List<String> exact = new ArrayList<>();
        List<String> roots = new ArrayList<>();
        List<String> whitelist = new ArrayList<>();

        boolean advertising = true;
        boolean blockIps = true;
        boolean blockDomains = true;
        boolean blockLinks = true;
        boolean blockDiscord = true;
        List<String> allowed = new ArrayList<>();
        List<String> tlds = new ArrayList<>();
    }

    private static final Map<Character, Character> LEET = new HashMap<>();

    static {
        LEET.put('0', 'o');
        LEET.put('1', 'i');
        LEET.put('3', 'e');
        LEET.put('4', 'a');
        LEET.put('5', 's');
        LEET.put('7', 't');
        LEET.put('8', 'b');
        LEET.put('@', 'a');
        LEET.put('$', 's');
        LEET.put('!', 'i');
        LEET.put('|', 'i');
        LEET.put('€', 'e');
        LEET.put('+', 't');
    }

    private static final String WILDCARDS = "*#?_%";

    private final Settings s;
    private final Set<String> exact = new HashSet<>();
    private final List<String> roots = new ArrayList<>();
    private final Set<String> exactNoDouble = new HashSet<>();
    private final List<String> rootsNoDouble = new ArrayList<>();
    private final Set<String> whitelist = new HashSet<>();
    /** "!" ile isaretli girisler: kullanici noktasiz "ı" yazdiysa eslesmez (sik/sık, sikik/sıkık). */
    private final Set<String> strict = new HashSet<>();
    private final List<String> fuzzyTargets = new ArrayList<>();

    private final Pattern ipPattern;
    private final Pattern discordPattern;
    private final Pattern linkPattern;
    private final Pattern domainPattern;
    private final List<String> allowed = new ArrayList<>();

    Detector(Settings settings) {
        this.s = settings;

        for (String w : settings.exact) {
            boolean strictEntry = w.startsWith("!");
            String e = entry(strictEntry ? w.substring(1) : w);
            if (e.length() >= 2) {
                if (strictEntry) {
                    strict.add(e);
                }
                exact.add(e);
                if (!hasDouble(e)) {
                    exactNoDouble.add(e);
                }
                if (e.length() >= settings.fuzzyMinLength) {
                    fuzzyTargets.add(e);
                }
            }
        }
        for (String w : settings.roots) {
            boolean strictEntry = w.startsWith("!");
            String e = entry(strictEntry ? w.substring(1) : w);
            if (e.length() >= 3) {
                if (strictEntry) {
                    strict.add(e);
                }
                roots.add(e);
                if (!hasDouble(e)) {
                    rootsNoDouble.add(e);
                }
                if (e.length() >= settings.fuzzyMinLength) {
                    fuzzyTargets.add(e);
                }
            }
        }
        for (String w : settings.whitelist) {
            String e = entry(w);
            if (!e.isEmpty()) {
                whitelist.add(e);
                whitelist.add(collapseRuns(e, 2, 1));
            }
        }

        for (String a : settings.allowed) {
            String n = normalizeAddress(a);
            if (!n.isEmpty()) {
                allowed.add(n);
            }
        }

        String tldAlt = buildTldAlternation(settings.tlds);
        String num = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
        String dot = "(?:\\s\\.\\s|\\.)";
        ipPattern = Pattern.compile("(?<![\\d.])(" + num + "(?:" + dot + num + "){3})(?![\\d])(?::(\\d{2,5}))?");
        discordPattern = Pattern.compile("(?:discord(?:app)?\\s?\\.\\s?gg|dsc\\s?\\.\\s?gg|discord(?:app)?\\s?\\.\\s?com\\s?/\\s?invite)\\s?/?\\s?[a-z0-9-]{2,}");
        linkPattern = Pattern.compile("(?:https?://|www\\.)[^\\s]+");
        domainPattern = Pattern.compile("(?<![a-z0-9-])((?:[a-z0-9][a-z0-9-]{0,61}" + dot + ")+(?:" + tldAlt + "))(?![a-z0-9-])(?::(\\d{2,5}))?(?:/[^\\s]*)?");
    }

    // ------------------------------------------------------------------ genel

    /** Temiz ise null doner. */
    Result check(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        if (s.profanity) {
            Result r = checkProfanity(text);
            if (r != null) {
                return r;
            }
        }
        if (s.advertising) {
            return checkAdvertising(text);
        }
        return null;
    }

    // ------------------------------------------------------------------ normallestirme

    static String fold(String input) {
        String t = Normalizer.normalize(input, Normalizer.Form.NFKC);
        t = t.replace('İ', 'i').replace('I', 'ı');
        t = t.toLowerCase(Locale.ROOT);
        t = t.replace('ı', 'i').replace('ç', 'c').replace('ğ', 'g').replace('ö', 'o').replace('ş', 's').replace('ü', 'u');
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        t = t.replaceAll("[\\u200B-\\u200F\\u2060\\uFEFF\\u00AD]", "");
        return t;
    }

    private static String entry(String word) {
        return fold(word).replaceAll("[^a-z0-9]", "");
    }

    private static boolean isAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static boolean hasDouble(String x) {
        for (int i = 1; i < x.length(); i++) {
            if (x.charAt(i) == x.charAt(i - 1)) {
                return true;
            }
        }
        return false;
    }

    /** Ayni karakter ardarda n veya daha fazla kez geciyor mu (uzatma: sııııktir). */
    private static boolean hasRun(String x, int n) {
        int run = 1;
        for (int i = 1; i < x.length(); i++) {
            run = Character.toLowerCase(x.charAt(i)) == Character.toLowerCase(x.charAt(i - 1)) ? run + 1 : 1;
            if (run >= n) {
                return true;
            }
        }
        return false;
    }

    private static String stripEdges(String w) {
        int a = 0;
        int b = w.length();
        while (a < b && !isAlnum(w.charAt(a))) {
            a++;
        }
        while (b > a && !isAlnum(w.charAt(b - 1))) {
            b--;
        }
        return w.substring(a, b);
    }

    /** Ayni harften minRun veya daha fazla ardarda varsa keep kadarina indirir. */
    private static String collapseRuns(String x, int minRun, int keep) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < x.length()) {
            int j = i;
            while (j < x.length() && x.charAt(j) == x.charAt(i)) {
                j++;
            }
            int run = j - i;
            int n = run >= minRun ? keep : run;
            for (int k = 0; k < n; k++) {
                sb.append(x.charAt(i));
            }
            i = j;
        }
        return sb.toString();
    }

    private static String leet(String x) {
        StringBuilder sb = new StringBuilder();
        for (char c : x.toCharArray()) {
            Character m = LEET.get(c);
            sb.append(m != null ? m : c);
        }
        return sb.toString();
    }

    private static String stripNonAlnum(String x) {
        StringBuilder sb = new StringBuilder();
        for (char c : x.toCharArray()) {
            if (isAlnum(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean hasLetter(String x) {
        for (char c : x.toCharArray()) {
            if (c >= 'a' && c <= 'z') {
                return true;
            }
        }
        return false;
    }

    private static int lev(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    // ------------------------------------------------------------------ kufur

    private Result checkProfanity(String text) {
        String f = fold(text);
        String[] raw = f.trim().split("\\s+");
        String[] original = text.trim().split("\\s+");
        boolean aligned = original.length == raw.length;

        for (int i = 0; i < raw.length; i++) {
            String core = stripEdges(raw[i]);
            if (core.isEmpty() || !hasLetter(core)) {
                continue;
            }
            boolean dotless = aligned && original[i].indexOf('ı') >= 0 && !hasRun(original[i], 3);
            Result r = matchToken(core, dotless);
            if (r != null) {
                return r;
            }
        }

        // "s i k t i r" gibi tek harflik ardisik parcalari birlestir
        StringBuilder run = new StringBuilder();
        int count = 0;
        for (String w : raw) {
            boolean single = w.length() == 1 && (isAlnum(w.charAt(0)) || LEET.containsKey(w.charAt(0)));
            if (single) {
                Character m = LEET.get(w.charAt(0));
                run.append(m != null ? m : w.charAt(0));
                count++;
            } else {
                Result r = flushRun(run, count);
                if (r != null) {
                    return r;
                }
                run.setLength(0);
                count = 0;
            }
        }
        return flushRun(run, count);
    }

    private Result flushRun(StringBuilder run, int count) {
        if (count >= 3 && hasLetter(run.toString())) {
            Result r = matchToken(run.toString(), false);
            if (r != null) {
                return new Result(Type.PROFANITY, r.match(), "spaced");
            }
        }
        return null;
    }

    private Set<String> baseForms(String core) {
        Set<String> forms = new LinkedHashSet<>();
        String leeted = stripNonAlnum(leet(core));
        forms.add(leeted);
        forms.add(leeted.replaceAll("[0-9]", ""));
        forms.add(stripNonAlnum(core));
        forms.add(stripNonAlnum(core).replaceAll("[0-9]", ""));
        for (String part : core.split("[^a-z0-9]+")) {
            if (part.length() >= 2) {
                forms.add(stripNonAlnum(leet(part)));
            }
        }
        forms.remove("");
        return forms;
    }

    private String stripWhitelisted(String c) {
        String cleaned = c;
        for (String w : whitelist) {
            if (w.length() >= 3 && cleaned.contains(w)) {
                cleaned = cleaned.replace(w, "#");
            }
        }
        return cleaned;
    }

    private String lookup(String c, Set<String> exactSet, List<String> rootList, boolean dotless) {
        if (exactSet.contains(c) && !whitelist.contains(c) && !(dotless && strict.contains(c))) {
            return c;
        }
        String cleaned = stripWhitelisted(c);
        for (String root : rootList) {
            if (dotless && strict.contains(root)) {
                continue;
            }
            if (cleaned.contains(root)) {
                return root;
            }
        }
        return null;
    }

    private Result matchToken(String core, boolean dotless) {
        Set<String> raws = new LinkedHashSet<>();
        Set<String> collapsed = new LinkedHashSet<>();
        for (String x : baseForms(core)) {
            raws.add(x);
            raws.add(collapseRuns(x, 3, 1));
            raws.add(collapseRuns(x, 3, 2));
            collapsed.add(collapseRuns(x, 2, 1));
        }

        for (String c : raws) {
            if (c.length() < 2) {
                continue;
            }
            String hit = lookup(c, exact, roots, dotless);
            if (hit != null) {
                return new Result(Type.PROFANITY, hit, c.equals(hit) ? "exact" : "root");
            }
        }
        for (String c : collapsed) {
            if (c.length() < 2) {
                continue;
            }
            String hit = lookup(c, exactNoDouble, rootsNoDouble, dotless);
            if (hit != null) {
                return new Result(Type.PROFANITY, hit, "stretched");
            }
        }

        Result wild = matchWildcard(core);
        if (wild != null) {
            return wild;
        }

        if (s.fuzzy) {
            for (String c : raws) {
                if (c.length() < s.fuzzyMinLength || whitelist.contains(c)) {
                    continue;
                }
                for (String target : fuzzyTargets) {
                    if (Math.abs(c.length() - target.length()) <= 1
                            && c.charAt(0) == target.charAt(0)
                            && !c.equals(target)
                            && !(dotless && strict.contains(target))
                            && lev(c, target) <= 1) {
                        return new Result(Type.PROFANITY, target, "fuzzy");
                    }
                }
            }
        }
        return null;
    }

    /** s*ktir, or#spu gibi yildizli/isaretli yazimlar. */
    private Result matchWildcard(String core) {
        int wild = 0;
        int letters = 0;
        StringBuilder p = new StringBuilder();
        for (char c : core.toCharArray()) {
            if (WILDCARDS.indexOf(c) >= 0) {
                p.append('.');
                wild++;
            } else {
                char m = LEET.getOrDefault(c, c);
                if (isAlnum(m)) {
                    p.append(m);
                    if (m >= 'a' && m <= 'z') {
                        letters++;
                    }
                }
            }
        }
        if (wild < 1 || wild > 2 || letters < 3) {
            return null;
        }
        Pattern pat = Pattern.compile(p.toString());
        for (String e : exact) {
            if (e.length() == p.length() && pat.matcher(e).matches() && !whitelist.contains(e)) {
                return new Result(Type.PROFANITY, e, "wildcard");
            }
        }
        for (String r : roots) {
            if (r.length() >= p.length() && pat.matcher(r).find() && r.length() <= p.length() + 2) {
                return new Result(Type.PROFANITY, r, "wildcard");
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ reklam

    private static String buildTldAlternation(List<String> tlds) {
        List<String> list = new ArrayList<>();
        for (String t : tlds) {
            String x = fold(t).replaceAll("[^a-z0-9.]", "");
            if (!x.isEmpty()) {
                list.add(x);
            }
        }
        if (list.isEmpty()) {
            list.add("com");
        }
        list.sort((a, b) -> Integer.compare(b.length(), a.length()));
        StringBuilder sb = new StringBuilder();
        for (String t : list) {
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(Pattern.quote(t));
        }
        return sb.toString();
    }

    private static String normalizeAddress(String a) {
        String n = fold(a).replaceAll("\\s+", "");
        n = n.replaceFirst("^https?://", "").replaceFirst("^www\\.", "");
        while (n.endsWith("/")) {
            n = n.substring(0, n.length() - 1);
        }
        return n;
    }

    private static String hostOf(String normalized) {
        String h = normalized;
        int slash = h.indexOf('/');
        if (slash >= 0) {
            h = h.substring(0, slash);
        }
        int colon = h.indexOf(':');
        if (colon >= 0) {
            h = h.substring(0, colon);
        }
        return h;
    }

    private boolean isAllowed(String candidate) {
        String n = normalizeAddress(candidate);
        String host = hostOf(n);
        for (String a : allowed) {
            if (n.equals(a) || n.startsWith(a + "/") || n.startsWith(a + ":")) {
                return true;
            }
            if (!a.contains("/") && (host.equals(a) || host.endsWith("." + a))) {
                return true;
            }
        }
        return false;
    }

    private String prepareForAds(String text) {
        String t = fold(text);
        t = t.replaceAll("\\s*[\\(\\[\\{]\\s*(?:\\.|nokta|dot)\\s*[\\)\\]\\}]\\s*", ".");
        t = t.replaceAll("(?<=[a-z0-9])\\s+(?:nokta|noktasi|dot|dut)\\s+(?=[a-z0-9])", ".");
        return t;
    }

    private Result checkAdvertising(String text) {
        String t = prepareForAds(text);

        if (s.blockIps) {
            Matcher m = ipPattern.matcher(t);
            while (m.find()) {
                String found = m.group().replaceAll("\\s+", "");
                if (!isAllowed(found)) {
                    return new Result(Type.ADVERTISING, found, "ip");
                }
            }
        }
        if (s.blockDiscord) {
            Matcher m = discordPattern.matcher(t);
            while (m.find()) {
                String found = m.group().replaceAll("\\s+", "");
                if (!isAllowed(found)) {
                    return new Result(Type.ADVERTISING, found, "discord");
                }
            }
        }
        if (s.blockLinks) {
            Matcher m = linkPattern.matcher(t);
            while (m.find()) {
                String found = m.group().replaceAll("\\s+", "");
                if (!isAllowed(found)) {
                    return new Result(Type.ADVERTISING, found, "link");
                }
            }
        }
        if (s.blockDomains) {
            Matcher m = domainPattern.matcher(t);
            while (m.find()) {
                String found = m.group().replaceAll("\\s+", "");
                if (!isAllowed(found)) {
                    return new Result(Type.ADVERTISING, found, "domain");
                }
            }
        }
        return null;
    }

    static List<String> list(String... items) {
        return new ArrayList<>(Arrays.asList(items));
    }
}
