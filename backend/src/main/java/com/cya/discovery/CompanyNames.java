package com.cya.discovery;

import org.jsoup.parser.Parser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Display names for discovered companies, from whatever the platform shows: a careers page title
 * ("Careers at Acme | Jobvite"), a hiring organization ("001 Prudential Ins Co of America"), a site name
 * ("US_Bank_Careers"), or as a last resort the tenant id ("pru"). Pure functions; see CompanyNamesTest.
 */
public final class CompanyNames {

    /** A name and where it came from (stored in companies.name_source). */
    public record Named(String name, String source) {}

    /** Words that say "career site", not who the company is. */
    private static final Set<String> GENERIC = Set.of(
            "careers", "career", "career site", "career sites", "careers site", "careers page", "career page",
            "jobs", "job", "job search", "search jobs", "search", "job board", "job openings", "openings", "current openings",
            "opportunities", "job opportunities", "career opportunities", "home", "welcome", "join us", "join our team",
            "work with us", "apply", "external", "external careers", "internal", "employment", "recruiting",
            "candidate experience", "candidate home", "search results", "talent community", "workday", "jobvite",
            "workable", "bamboohr", "smartrecruiters", "icims", "oracle", "successfactors", "sap successfactors",
            "taleo", "site", "global", "en", "en us", "us", "usa", "north america", "page not found", "error", "login",
            "sign in", "untitled", "null", "undefined", "all jobs", "open positions");

    /** Platform branding inside titles: "Acme Careers | Powered by Jobvite". */
    private static final Pattern POWERED_BY = Pattern.compile(
            "\\s*[|\\-–—:]?\\s*(powered by|hosted by)\\s+\\S.*$", Pattern.CASE_INSENSITIVE);

    private static final Pattern SEPARATORS = Pattern.compile("\\s+[|–—•·:]\\s+|\\s+-\\s+");

    private static final Pattern AT_FORM = Pattern.compile(
            "^(?:careers|jobs|job openings|current openings|open positions|working|work|life|opportunities|join us)"
                    + "\\s+(?:at|with)\\s+(.+)$", Pattern.CASE_INSENSITIVE);

    /** Trailing words that describe the page: "Acme Careers", "Acme Jobs", "Acme External Career Site". */
    private static final Pattern TRAILING = Pattern.compile(
            "(?:[\\s_-]+(?:external|internal|global|us|usa|na|new|careers?|career\\s*site|careers?\\s*page|jobs?|job\\s*board"
                    + "|openings?|current\\s+openings|job\\s+openings|opportunities|portal|site|search|home|recruiting"
                    + "|talent\\s+community|candidate\\s+(?:home|experience)))+$",
            Pattern.CASE_INSENSITIVE);

    /** Entity codes in hiring organizations: "001 Prudential ...", "1000 - Acme". */
    private static final Pattern LEADING_CODE = Pattern.compile("^([0-9]{3,6})(?:\\s*[-–:]\\s*|\\s+)(?=\\p{L})");
    // "001 Prudential", "159 El Carmen", "1000 - Acme"; not "3M", "7-Eleven", "23andMe" ("2020 Companies": see tenant)

    /**
     * Legal-entity endings only. Not "Co", "Company" or "of America" on their own: they are part of names
     * ("The Weather Company", "Bank of America", "Wight & Company"). "Co" goes only in "Co. Ltd" and "& Co".
     */
    private static final Pattern LEGAL = Pattern.compile(
            "(?:,?\\s+(?:inc|incorporated|llc|l\\.l\\.c|ltd|limited|corp|corporation|n\\.a|na|plc|lp|l\\.p|llp|l\\.l\\.p|"
                    + "gmbh|s\\.a|ag|bv|b\\.v|sa|nv|n\\.v|kg|se|sas|s\\.a\\.s|srl|s\\.r\\.l|spa|s\\.p\\.a|oy|ab|ulc|"
                    + "(?:pty|pte)\\.?\\s+(?:ltd|limited)|co\\.?,?\\s+(?:ltd|limited)|&\\s*co\\.?,?\\s+(?:kg|llc|ltd|limited|inc)|"
                    + "ins\\s+co(?:\\s+of\\s+america)?|and\\s+subsidiaries|&\\s+subsidiaries)\\.?)+$",
            Pattern.CASE_INSENSITIVE);

    /** Strips legal endings; a dot is only removed as part of one ("Inc."), never from "Liquid I.V.". */
    private static String stripLegal(String name) {
        String t = name.trim().replaceAll("[,\\s]+$", "");
        t = LEGAL.matcher(t).replaceAll("").trim();
        return t.replaceAll("[,\\s]+$", "");
    }

    private static final Pattern CAMEL = Pattern.compile("(?<=[a-z])(?=[A-Z])");

    private CompanyNames() {}

    /** The company name inside a careers page title (or og:site_name), or null if it only says "Careers". */
    public static String fromTitle(String title) {
        if (title == null) return null;
        String t = Parser.unescapeEntities(title, false).replace(' ', ' ').trim();
        t = POWERED_BY.matcher(t).replaceAll("").trim();
        // "Careers at Acme | Jobvite": try each part, best (non-generic, longest-meaning) first
        List<String> parts = new ArrayList<>(Arrays.asList(SEPARATORS.split(t)));
        for (String part : parts) {
            String name = clean(part);
            if (name != null) return name;
        }
        return null;
    }

    /** A legal entity name, made readable: no entity code, no "Inc." / "LLC" / "Ins Co of America". */
    public static String fromOrganization(String org) {
        return fromOrganization(org, null);
    }

    /** @param tenant the platform id: a leading number it starts with is the name ("2020 Companies"), not a code */
    public static String fromOrganization(String org, String tenant) {
        if (org == null) return null;
        String t = org.trim();
        Matcher code = LEADING_CODE.matcher(t);
        if (code.find() && (tenant == null || !tenant.startsWith(code.group(1)))) t = t.substring(code.end());
        t = stripLegal(t);
        return acceptable(t) ? t : null;
    }

    /** "ANHEUSER-BUSCH" -> "Anheuser-Busch"; acronyms (4 letters or fewer: "USA", "3M") stay. */
    static String unshout(String s) {
        if (!s.matches(".*[A-Z]{5,}.*") || !s.equals(s.toUpperCase(java.util.Locale.ROOT))) return s;
        Matcher m = Pattern.compile("\\p{L}{5,}").matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String w = m.group();
            m.appendReplacement(sb, w.charAt(0) + w.substring(1).toLowerCase(java.util.Locale.ROOT));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Words that don't name a company on their own ("Manufacturing" shared by a plant and its parent). */
    private static final Set<String> NOT_DISTINCTIVE = Set.of("manufacturing", "services", "service", "group",
            "holdings", "holding", "company", "partners", "insurance", "international", "global", "solutions",
            "technologies", "technology", "distribution", "retail", "learning", "health", "healthcare", "bank",
            "financial", "investments", "business", "private", "management", "systems", "industries", "usa", "us",
            "america", "north", "of", "and", "&", "the", "-", "inc", "corp");

    /**
     * The company behind several jobs' hiring organizations: the longest run of words they all share, anywhere in
     * the name ("PAN 3M Panama Pacifico" + "USA 3M Company" -> "3M"; "AllianceBernstein Investments Taiwan" +
     * "AllianceBernstein L.P." -> "AllianceBernstein"), else one most of them share (2 of 3: one job may belong to
     * another company). The run needs a distinctive word ("Manufacturing" alone is not a company). Null if
     * nothing qualifies: use the site name instead.
     */
    public static String commonOrganization(List<String> orgs) {
        return commonOrganization(orgs, null);
    }

    public static String commonOrganization(List<String> orgs, String tenant) {
        List<List<String>> names = new ArrayList<>();
        for (String o : orgs) {
            String c = fromOrganization(o, tenant);
            if (c != null) names.add(Arrays.asList(c.split("\\s+")));
        }
        if (names.isEmpty()) return null;
        if (names.size() == 1) return unshout(String.join(" ", names.getFirst()));
        int all = names.size(), most = all / 2 + 1;
        String best = bestRun(names, all);
        if (best == null && most < all) best = bestRun(names, most);
        // HR systems often hold entity names in capitals; platform names ("ABOUT YOU") keep their styling
        return best == null ? null : unshout(fromOrganization(best, tenant));
    }

    /** The longest word run (then the earliest) found in at least {@code needed} of the names. */
    private static String bestRun(List<List<String>> names, int needed) {
        String best = null;
        int bestLen = 0;
        for (List<String> source : names) {
            for (int i = 0; i < source.size(); i++) {
                for (int j = source.size(); j > i; j--) {
                    List<String> run = trimConnectors(source.subList(i, j));
                    if (run.size() <= bestLen || run.stream().allMatch(w -> NOT_DISTINCTIVE.contains(norm(w)))) continue;
                    long count = names.stream().filter(n -> contains(n, run)).count();
                    if (count >= needed) {
                        best = String.join(" ", run);
                        bestLen = run.size();
                    }
                }
            }
        }
        return best;
    }

    private static List<String> trimConnectors(List<String> run) {
        int a = 0, b = run.size();
        while (a < b && run.get(a).matches("(?i)&|and|of|the|for|-|–|,")) a++;
        while (b > a && run.get(b - 1).matches("(?i)&|and|of|the|for|-|–|,|\\(.*")) b--;
        return run.subList(a, b);
    }

    private static String norm(String w) {
        return w.toLowerCase(java.util.Locale.ROOT).replaceAll("[,.()]", "");
    }

    private static boolean contains(List<String> name, List<String> run) {
        outer:
        for (int i = 0; i + run.size() <= name.size(); i++) {
            for (int k = 0; k < run.size(); k++) {
                if (!norm(name.get(i + k)).equals(norm(run.get(k)))) continue outer;
            }
            return true;
        }
        return false;
    }

    /**
     * A stored name cleaned again with today's rules, by where it came from (no network). Names from the platform
     * or a job's hiring organization get the legal-entity rules, page titles the title rules, the rest (site,
     * tenant, Phase 1b boards) only lose a legal suffix. Unchanged if the result would not be a usable name.
     */
    public static String recleaned(String name, String source) {
        if (name == null) return null;
        String r = switch (source == null ? "" : source) {
            case "platform", "hiring-org" -> fromOrganization(name);
            case "page-title" -> fromTitle(name);
            default -> {
                String t = stripLegal(name);
                yield acceptable(t) ? t : null;
            }
        };
        return r == null || r.isBlank() ? name : r;
    }

    /** A Workday site id ("US_Bank_Careers", "CapitalOne", "External"): its words, minus the generic ones. */
    public static String fromSite(String site) {
        if (site == null) return null;
        String words = Arrays.stream(CAMEL.matcher(site).replaceAll(" ").split("[\\s_.-]+"))
                .filter(w -> !w.isEmpty()).collect(Collectors.joining(" "));
        return shortIdUpper(clean(words));
    }

    /** "aam", "3m", "acg": a short lowercase id is an acronym. */
    private static String shortIdUpper(String s) {
        return s != null && s.matches("[a-z0-9]{2,4}") ? s.toUpperCase(java.util.Locale.ROOT) : s;
    }

    /** The last resort: the tenant / account id, title-cased ("capitalone" -> "Capitalone"). */
    public static String fromTenant(String tenant) {
        if (tenant == null || tenant.isBlank()) return null;
        return tenant.matches("[a-z0-9]{2,4}") ? tenant.toUpperCase(java.util.Locale.ROOT) : BoardConfigs.humanize(tenant);
    }

    /** The first usable name, in order. */
    public static Named first(Named... candidates) {
        for (Named c : candidates) if (c != null && acceptable(c.name())) return c;
        return null;
    }

    public static Named named(String name, String source) {
        return name == null ? null : new Named(name, source);
    }

    static String clean(String s) {
        if (s == null) return null;
        String t = s.replace('_', ' ').trim();
        Matcher at = AT_FORM.matcher(t);
        if (at.matches()) t = at.group(1);
        t = TRAILING.matcher(t).replaceAll("").trim();
        t = stripLegal(t); // "Careers | ActioNet, Inc." -> "ActioNet"
        t = t.replaceAll("^(?:the\\s+)?(?:official\\s+)?", "").replaceAll("['’]s$", "").trim();
        t = t.replaceAll("[\\s|:,–—-]+$", "").trim();
        return acceptable(t) ? t : null;
    }

    static boolean acceptable(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 2 || t.length() > 80) return false;
        if (!t.matches(".*\\p{L}.*")) return false;
        return !GENERIC.contains(t.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N} ]", "").trim());
    }
}
