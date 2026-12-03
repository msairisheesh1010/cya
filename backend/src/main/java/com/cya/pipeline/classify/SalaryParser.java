package com.cya.pipeline.classify;

import com.cya.adapters.RawJob;
import com.cya.pipeline.classify.Classification.Salary;
import com.cya.pipeline.classify.Classification.SalaryPeriod;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pay from, in order: the ATS's structured salary, the ATS's salary summary text (Ashby), the title
 * ("($17.25 - $19/hr)"), the description ("The base pay range for this role is $150,000 - $190,000").
 * <p>
 * Figures are kept as posted: an hourly rate stays hourly ({@link SalaryPeriod#HOUR}). The yearly
 * equivalents (hourly x 2080, monthly x 12) exist only for filtering and sorting. Amounts next to words like
 * bonus, equity, 401(k) or funding are ignored, as are ranges outside plausible bounds.
 */
public final class SalaryParser {

    static final BigDecimal HOURS_PER_YEAR = BigDecimal.valueOf(2080);
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    private static final BigDecimal MIN_YEAR = BigDecimal.valueOf(20_000);
    private static final BigDecimal MAX_YEAR = BigDecimal.valueOf(1_500_000);
    private static final BigDecimal MIN_HOUR = BigDecimal.valueOf(7);
    private static final BigDecimal MAX_HOUR = BigDecimal.valueOf(500);

    private static final String NUM = "(\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?|\\d+(?:\\.\\d{1,2})?)";
    private static final Pattern AMOUNT = Pattern.compile(
            "\\$\\s?" + NUM + "\\s?(k|thousand)?(?:\\s*usd)?"
                    + "(?:\\s*(?:-|–|—|to)\\s*(?:usd\\s*)?\\$?\\s?" + NUM + "\\s?(k|thousand)?)?");
    private static final Pattern BIG_SUFFIX = Pattern.compile("^\\s?(m|mm|b|bn|million|billion)\\b");
    private static final Pattern HOUR_MARK = Pattern.compile("^[^.$\\n]{0,30}?(per hour|/ ?hour|/ ?hr\\b|an hour|hourly|ph\\b)");
    private static final Pattern YEAR_MARK = Pattern.compile("^[^.$\\n]{0,40}?(per year|/ ?year|/ ?yr\\b|a year|per annum|annually|annual|yearly|salary)");
    private static final Pattern OTHER_PERIOD = Pattern.compile("^[^.$\\n]{0,25}?(per (day|week|month|shift|visit|session|diem)|/ ?(day|week|month|mo|wk)\\b|a (day|week|month)|daily|weekly|monthly)");
    private static final Pattern HOUR_BEFORE = Pattern.compile("(hourly|hour rate|per hour)[^.$]{0,40}$");
    private static final Pattern PAY_CONTEXT = Pattern.compile(
            "(salary|compensation|pay|wage|base|rate|range|ote|earn|hourly|annual|remuneration|starting at|starts at)");
    // The amount itself is a bonus, budget, funding round...: "$5,000 sign-on bonus", "raised $40M", "a $1,500
    // learning stipend". A salary followed by "+ equity" or "plus bonus" is still a salary.
    private static final Pattern EXCLUDE_AFTER = Pattern.compile(
            "^\\s*(in |of |per year in |annual |yearly |one[- ]time |monthly )?(bonus|bonuses|stipend|sign[- ]?on|referral|funding|credits?|reimburse|allowance|budget|fees?|grants?|investment|valuation|revenue|arr|deposit|equity|rsus?|stock|in equity|learning|education|wellness|home office|relocation|retention|commission|gift|donation|match|tuition|cash back|discount|series)\\b");
    private static final Pattern EXCLUDE_BEFORE = Pattern.compile(
            "\\b(bonus|bonuses|stipend|sign[- ]?on|referral|reimburse\\w*|allowance|budget|raised|funding|valuation|revenue|grants?|fees?|tuition|wellness|401\\(?k\\)?|commission|relocation|retention|match(ing)?|assets|series [a-f]|invest\\w*|spend|saved?|savings)\\b[^.$\\n]{0,20}$");

    private SalaryParser() {}

    /**
     * @param hints       structured ATS fields (RawJob.Extra keys), possibly empty
     * @param salaryText  the ATS's human-readable salary summary, may be null
     */
    public static Salary parse(Map<String, String> hints, String salaryText, String title, String description) {
        Salary s = fromHints(hints);
        if (s != null) return s;
        if (salaryText != null && (s = fromText(salaryText, false)) != null) return s;
        if (title != null && (s = fromText(title, false)) != null) return s;
        if (description != null) return fromText(description, true);
        return null;
    }

    static Salary fromHints(Map<String, String> h) {
        BigDecimal min = decimal(h.get(RawJob.Extra.SALARY_MIN));
        BigDecimal max = decimal(h.get(RawJob.Extra.SALARY_MAX));
        if (min == null && max == null) return null;
        String currency = h.getOrDefault(RawJob.Extra.SALARY_CURRENCY, "USD");
        String interval = h.get(RawJob.Extra.SALARY_INTERVAL);
        SalaryPeriod period;
        if ("HOUR".equals(interval)) period = SalaryPeriod.HOUR;
        else if ("MONTH".equals(interval)) {
            // Monthly pay has no column of its own; keep it as the yearly figure.
            period = SalaryPeriod.YEAR;
            if (min != null) min = min.multiply(BigDecimal.valueOf(12));
            if (max != null) max = max.multiply(BigDecimal.valueOf(12));
        } else if ("YEAR".equals(interval) || interval == null) period = SalaryPeriod.YEAR;
        else return null;
        if (min == null) min = max;
        if (max == null) max = min;
        if (!plausible(min, max, period)) return null;
        return salary(min, max, currency, period);
    }

    private record Found(BigDecimal lo, BigDecimal hi, SalaryPeriod period, int start) {}

    /**
     * @param needContext require a pay word shortly before the amount (descriptions mention many other
     *                    dollar figures); salary summaries and titles don't need it
     */
    static Salary fromText(String text, boolean needContext) {
        if (text.indexOf('$') < 0) return null;
        String t = text.toLowerCase(Locale.ROOT);
        var found = new ArrayList<Found>();
        Matcher m = AMOUNT.matcher(t);
        while (m.find()) {
            Found f = candidate(t, m, needContext);
            if (f == null) continue;
            // Several ranges usually means one per pay zone: use the span of those in the first salary block.
            if (!found.isEmpty() && (f.period() != found.getFirst().period() || f.start() - found.getFirst().start() > 1500)) {
                break;
            }
            found.add(f);
        }
        if (found.isEmpty()) return null;
        BigDecimal lo = found.stream().map(Found::lo).min(BigDecimal::compareTo).orElseThrow();
        BigDecimal hi = found.stream().map(Found::hi).max(BigDecimal::compareTo).orElseThrow();
        return salary(lo, hi, "USD", found.getFirst().period());
    }

    private static Found candidate(String t, Matcher m, boolean needContext) {
        BigDecimal lo = number(m.group(1));
        BigDecimal hi = m.group(3) == null ? lo : number(m.group(3));
        if (lo == null || hi == null) return null;
        boolean kLo = m.group(2) != null, kHi = m.group(4) != null;
        // "$60-80k": the k applies to both
        if (kHi && !kLo && lo.compareTo(THOUSAND) < 0) kLo = true;
        if (kLo) lo = lo.multiply(THOUSAND);
        if (kHi || (m.group(3) == null && kLo)) hi = hi.multiply(THOUSAND);

        String after = t.substring(m.end(), Math.min(t.length(), m.end() + 60));
        String before = t.substring(Math.max(0, m.start() - 250), m.start());
        if (BIG_SUFFIX.matcher(after).find()) return null;
        if (EXCLUDE_AFTER.matcher(after).find() || EXCLUDE_BEFORE.matcher(before).find()) return null;
        if (OTHER_PERIOD.matcher(after).find()) return null;

        SalaryPeriod period;
        if (HOUR_MARK.matcher(after).find() || HOUR_BEFORE.matcher(before).find()) period = SalaryPeriod.HOUR;
        else if (YEAR_MARK.matcher(after).find()) period = SalaryPeriod.YEAR;
        else if (hi.compareTo(MAX_HOUR) <= 0) period = SalaryPeriod.HOUR;
        else if (lo.compareTo(MIN_YEAR) >= 0) period = SalaryPeriod.YEAR;
        else return null;

        if (needContext && !PAY_CONTEXT.matcher(before).find()) return null;
        if (lo.compareTo(hi) > 0) return null;
        if (!plausible(lo, hi, period)) return null;
        return new Found(lo, hi, period, m.start());
    }

    static boolean plausible(BigDecimal lo, BigDecimal hi, SalaryPeriod period) {
        BigDecimal min = period == SalaryPeriod.HOUR ? MIN_HOUR : MIN_YEAR;
        BigDecimal max = period == SalaryPeriod.HOUR ? MAX_HOUR : MAX_YEAR;
        if (lo.compareTo(min) < 0 || hi.compareTo(max) > 0 || lo.compareTo(hi) > 0) return false;
        // A top more than 4x the bottom is not one role's range.
        return hi.compareTo(lo.multiply(BigDecimal.valueOf(4))) <= 0;
    }

    private static Salary salary(BigDecimal min, BigDecimal max, String currency, SalaryPeriod period) {
        boolean usd = currency == null || currency.equalsIgnoreCase("USD");
        BigDecimal factor = period == SalaryPeriod.HOUR ? HOURS_PER_YEAR : BigDecimal.ONE;
        // Yearly equivalents only for USD, so a salary filter never compares across currencies.
        return new Salary(scale(min), scale(max), currency == null ? "USD" : currency.toUpperCase(Locale.ROOT), period,
                usd ? scale(min.multiply(factor)) : null, usd ? scale(max.multiply(factor)) : null);
    }

    private static BigDecimal scale(BigDecimal d) {
        return d.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal number(String s) {
        if (s == null) return null;
        try {
            return new BigDecimal(s.replace(",", ""));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal decimal(String s) {
        if (s == null) return null;
        try {
            BigDecimal d = new BigDecimal(s.trim());
            return d.signum() > 0 ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Only for tests and the report. */
    static List<String> amounts(String text) {
        var out = new ArrayList<String>();
        Matcher m = AMOUNT.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) out.add(m.group());
        return out;
    }
}
