package com.cya.pipeline;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Decides whether a job is in the US and extracts city/state from messy ATS location strings such as
 * "New York, NY (HQ)", "US-Remote", "Seattle, San Francisco, New York City", "Remote (Canada)", "N/A".
 *
 * <p>Approach: split into segments (";", "|", "/", " or ", " & "), classify each segment as US, FOREIGN,
 * REMOTE_ONLY or UNKNOWN, then combine: the job counts as US if <em>any</em> segment is US. A bare
 * "Remote" with no country is assumed US-eligible (we only track US-facing boards), unless the source's
 * structured country says otherwise. Pure and stateless.
 */
@Component
public class LocationParser {

    public record Hints(String country, String region, String city, String fallbackText) {
        public static final Hints NONE = new Hints(null, null, null, null);
    }

    /** @param confidence why the job counts as US; null when {@code us} is false */
    public record ParsedLocation(boolean us, String city, String state, String country, boolean remote,
                                 LocationConfidence confidence) {
        static final ParsedLocation NOT_US = new ParsedLocation(false, null, null, null, false, null);
    }

    enum Verdict { US, FOREIGN, REMOTE_ONLY, UNKNOWN }

    record Segment(Verdict verdict, String city, String state, boolean remote) {}

    // ---------------------------------------------------------------- reference data

    static final Map<String, String> STATE_NAMES = new LinkedHashMap<>();
    static final Set<String> STATE_CODES;

    static {
        String[][] states = {
                {"AL", "Alabama"}, {"AK", "Alaska"}, {"AZ", "Arizona"}, {"AR", "Arkansas"}, {"CA", "California"},
                {"CO", "Colorado"}, {"CT", "Connecticut"}, {"DE", "Delaware"}, {"FL", "Florida"}, {"GA", "Georgia"},
                {"HI", "Hawaii"}, {"ID", "Idaho"}, {"IL", "Illinois"}, {"IN", "Indiana"}, {"IA", "Iowa"},
                {"KS", "Kansas"}, {"KY", "Kentucky"}, {"LA", "Louisiana"}, {"ME", "Maine"}, {"MD", "Maryland"},
                {"MA", "Massachusetts"}, {"MI", "Michigan"}, {"MN", "Minnesota"}, {"MS", "Mississippi"},
                {"MO", "Missouri"}, {"MT", "Montana"}, {"NE", "Nebraska"}, {"NV", "Nevada"},
                {"NH", "New Hampshire"}, {"NJ", "New Jersey"}, {"NM", "New Mexico"}, {"NY", "New York"},
                {"NC", "North Carolina"}, {"ND", "North Dakota"}, {"OH", "Ohio"}, {"OK", "Oklahoma"},
                {"OR", "Oregon"}, {"PA", "Pennsylvania"}, {"RI", "Rhode Island"}, {"SC", "South Carolina"},
                {"SD", "South Dakota"}, {"TN", "Tennessee"}, {"TX", "Texas"}, {"UT", "Utah"}, {"VT", "Vermont"},
                {"VA", "Virginia"}, {"WA", "Washington"}, {"WV", "West Virginia"}, {"WI", "Wisconsin"},
                {"WY", "Wyoming"}, {"DC", "District of Columbia"}, {"PR", "Puerto Rico"}};
        for (String[] s : states) STATE_NAMES.put(s[1].toLowerCase(Locale.ROOT), s[0]);
        STATE_CODES = STATE_NAMES.values().stream().collect(Collectors.toUnmodifiableSet());
    }

    /** lower-case city (or alias) -> {display name, state}. Only cities common on tech job boards. */
    static final Map<String, String[]> US_CITIES = new LinkedHashMap<>();

    static {
        Object[][] cities = {
                {"CA", "San Francisco", "South San Francisco", "San Jose", "Palo Alto", "Mountain View", "Menlo Park",
                        "Sunnyvale", "Santa Clara", "Cupertino", "Redwood City", "San Mateo", "Foster City",
                        "Oakland", "Berkeley", "Emeryville", "Los Gatos", "Milpitas", "Fremont", "Pleasanton",
                        "Los Angeles", "Santa Monica", "Culver City", "Playa Vista", "Irvine", "San Diego",
                        "Sacramento", "Burlingame", "San Bruno", "Hawthorne", "El Segundo", "Costa Mesa"},
                {"NY", "New York City", "New York", "NYC", "Brooklyn", "Manhattan"},
                {"WA", "Seattle", "Bellevue", "Redmond", "Kirkland"},
                {"TX", "Austin", "Dallas", "Houston", "San Antonio", "Plano", "Irving"},
                {"MA", "Boston", "Cambridge", "Somerville", "Waltham", "Burlington"},
                {"IL", "Chicago"}, {"GA", "Atlanta"}, {"CO", "Denver", "Boulder"},
                {"DC", "Washington DC", "Washington D.C.", "Washington, D.C."},
                {"VA", "Arlington", "Reston", "McLean", "Herndon", "Chantilly"},
                {"MD", "Baltimore", "Bethesda", "Columbia"},
                {"OR", "Portland"}, {"UT", "Salt Lake City", "Lehi", "Draper"}, {"AZ", "Phoenix", "Scottsdale", "Tempe"},
                {"FL", "Miami", "Tampa", "Orlando", "Jacksonville"},
                {"NC", "Raleigh", "Durham", "Charlotte", "Research Triangle"},
                {"PA", "Pittsburgh", "Philadelphia"}, {"MN", "Minneapolis"}, {"MI", "Detroit", "Ann Arbor"},
                {"OH", "Columbus", "Cincinnati", "Cleveland"}, {"TN", "Nashville"}, {"MO", "St. Louis", "Kansas City"},
                {"IN", "Indianapolis"}, {"NV", "Las Vegas"}, {"NJ", "Jersey City", "Hoboken", "Princeton"},
                {"WI", "Madison", "Milwaukee"}, {"MT", "Bozeman"}, {"ID", "Boise"}, {"NE", "Omaha"}};
        for (Object[] row : cities) {
            String state = (String) row[0];
            for (int i = 1; i < row.length; i++) {
                String name = (String) row[i];
                String display = switch (name) {
                    case "NYC", "New York City", "Manhattan" -> "New York";
                    case "Washington DC", "Washington D.C.", "Washington, D.C." -> "Washington";
                    default -> name;
                };
                US_CITIES.put(name.toLowerCase(Locale.ROOT), new String[]{display, state});
            }
        }
        US_CITIES.put("sf", new String[]{"San Francisco", "CA"});
        US_CITIES.put("sf bay area", new String[]{"San Francisco", "CA"});
        US_CITIES.put("bay area", new String[]{"San Francisco", "CA"});
        US_CITIES.put("silicon valley", new String[]{"San Jose", "CA"});
    }

    static final List<String> FOREIGN_NAMES = List.of(
            // countries
            "canada", "united kingdom", "england", "scotland", "wales", "ireland", "northern ireland", "germany",
            "france", "spain", "portugal", "italy", "netherlands", "belgium", "switzerland", "austria", "sweden",
            "norway", "denmark", "finland", "poland", "czech republic", "czechia", "romania", "hungary", "greece",
            "ukraine", "lithuania", "latvia", "estonia", "serbia", "croatia", "bulgaria", "turkey", "israel",
            "united arab emirates", "saudi arabia", "egypt", "nigeria", "kenya", "south africa", "india",
            "pakistan", "bangladesh", "sri lanka", "singapore", "malaysia", "indonesia", "philippines", "vietnam",
            "thailand", "japan", "south korea", "korea", "china", "hong kong", "taiwan", "australia",
            "new zealand", "mexico", "brazil", "argentina", "chile", "colombia", "peru", "costa rica", "uruguay",
            "luxembourg",
            // regions
            "europe", "emea", "apac", "latam", "latin america", "asia", "asia pacific", "middle east", "anz",
            // cities
            "london", "manchester", "edinburgh", "belfast", "dublin", "cork", "toronto", "vancouver", "montreal",
            "ottawa", "calgary", "waterloo", "berlin", "munich", "hamburg", "frankfurt", "paris", "amsterdam",
            "rotterdam", "brussels", "zurich", "geneva", "vienna", "stockholm", "oslo", "copenhagen", "helsinki",
            "warsaw", "krakow", "kraków", "wroclaw", "prague", "bucharest", "budapest", "madrid", "barcelona",
            "lisbon", "milan", "rome", "athens", "istanbul", "tel aviv", "dubai", "abu dhabi", "riyadh",
            "bangalore", "bengaluru", "hyderabad", "pune", "chennai", "mumbai", "gurgaon", "gurugram", "noida",
            "new delhi", "delhi", "tokyo", "osaka", "seoul", "beijing", "shanghai", "shenzhen", "taipei",
            "sydney", "melbourne", "brisbane", "auckland", "mexico city", "guadalajara", "são paulo", "sao paulo",
            "buenos aires", "bogota", "bogotá", "santiago", "lima", "manila", "jakarta", "kuala lumpur", "bangkok",
            "ho chi minh city", "lagos", "nairobi", "cape town", "vilnius", "riga", "tallinn", "kyiv", "belgrade",
            // canadian provinces
            "ontario", "quebec", "british columbia", "alberta", "manitoba", "nova scotia");

    /** Cities where ", CA" means Canada, not California. */
    static final Set<String> CANADIAN_CITIES = Set.of("toronto", "vancouver", "montreal", "ottawa", "calgary",
            "waterloo", "edmonton", "winnipeg", "quebec city", "halifax", "victoria", "mississauga", "kitchener");

    // ---------------------------------------------------------------- patterns

    private static final Pattern SPLIT = Pattern.compile("\\s*(?:;|\\||/|\\n|\\s&\\s|\\s+or\\s+|\\s+and\\s+)\\s*");
    private static final Pattern PARENS = Pattern.compile("\\(([^)]*)\\)");
    private static final Pattern DC = Pattern.compile("\\bD\\.\\s?C\\.?", Pattern.CASE_INSENSITIVE);
    private static final Pattern CITY_STATE_CODE =
            Pattern.compile("^\\s*([^,]+?)\\s*,\\s*([A-Za-z]{2})(?:\\s+\\d{5})?\\s*(?:,\\s*(.*))?$");
    private static final Pattern CITY_STATE_NAME = Pattern.compile(
            "^\\s*([^,]+?)\\s*,\\s*(" + alternation(STATE_NAMES.keySet()) + ")\\s*(?:,\\s*(.*))?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern US_MARKER = Pattern.compile(
            "(?<![A-Za-z])(?:US|U\\.S\\.(?:A\\.?)?|U\\.S|USA)(?![A-Za-z])"
                    + "|(?i:\\b(?:united states(?: of america)?|usa|north america)\\b)");
    private static final Pattern US_CITY = Pattern.compile("\\b(" + alternation(US_CITIES.keySet()) + ")\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STATE_NAME = Pattern.compile("\\b(" + alternation(STATE_NAMES.keySet()) + ")\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOREIGN = Pattern.compile("\\b(" + alternation(FOREIGN_NAMES) + ")\\b",
            Pattern.CASE_INSENSITIVE);
    /** Upper-case codes that are never US: country/region abbreviations, Canadian provinces, ISO alpha-3. */
    private static final Pattern FOREIGN_CODE = Pattern.compile(
            "(?<![A-Za-z])(?:UK|EU|UAE|EMEA|APAC|APJ|LATAM|ANZ)(?![A-Za-z])"
                    + "|,\\s*(?:ON|QC|BC|AB|MB|SK|NS|NB|NL|PE|GBR|CAN|IND|DEU|FRA|SWE|NLD|IRL|AUS|SGP|JPN|BRA|MEX|ESP|POL|ISR|CHE|GB|IE|FR|NL|SE|SG|JP|AU)\\b");
    private static final Pattern REMOTE = Pattern.compile(
            "\\b(remote|anywhere|distributed|work from home|wfh|virtual)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN_REGION = Pattern.compile(
            "\\b(global|worldwide|world wide|anywhere|amer|americas)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern REMOTE_ONLY = Pattern.compile(
            "^(?:fully |100% )?(?:remote|anywhere|distributed|work from home|virtual)(?: first| only| friendly)?$",
            Pattern.CASE_INSENSITIVE);

    // ---------------------------------------------------------------- API

    public ParsedLocation parse(String raw) {
        return parse(raw, Hints.NONE);
    }

    public ParsedLocation parse(String raw, Hints hints) {
        String hintCountry = normalizeCountry(hints.country());
        var main = classifyAll(raw);
        // Main text says nothing useful (e.g. "N/A") -> try the fallback text (e.g. Greenhouse offices).
        final boolean usedFallback =
                main.stream().allMatch(s -> s.verdict() == Verdict.UNKNOWN) && hints.fallbackText() != null;
        final List<Segment> segments = usedFallback ? classifyAll(hints.fallbackText()) : main;

        // Remote only counts where it applies to the US: "NYC; Remote (Canada)" is not a remote US job.
        boolean remote = segments.stream().anyMatch(s -> s.remote()
                && (s.verdict() == Verdict.US || s.verdict() == Verdict.REMOTE_ONLY));
        Segment firstUs = segments.stream().filter(s -> s.verdict() == Verdict.US && s.state() != null).findFirst()
                .or(() -> segments.stream().filter(s -> s.verdict() == Verdict.US).findFirst())
                .orElse(null);

        LocationConfidence confidence;
        if (firstUs != null) {
            confidence = usedFallback ? LocationConfidence.US_FROM_OFFICE : LocationConfidence.US_EXPLICIT;
        } else if ("US".equals(hintCountry)) {
            confidence = LocationConfidence.US_EXPLICIT;                  // structured country field
        } else if (hintCountry != null) {
            return ParsedLocation.NOT_US;                                 // structured non-US country wins
        } else if (segments.stream().anyMatch(s -> s.verdict() == Verdict.FOREIGN)) {
            return ParsedLocation.NOT_US;
        } else if (segments.stream().anyMatch(s -> s.verdict() == Verdict.REMOTE_ONLY)) {
            confidence = LocationConfidence.REMOTE_UNSPECIFIED;
        } else {
            return ParsedLocation.NOT_US;
        }

        String city = firstUs != null ? firstUs.city() : null;
        String state = firstUs != null ? firstUs.state() : null;
        if (state == null && "US".equals(hintCountry)) {
            state = stateCode(hints.region());
            if (city == null && state != null) city = blankToNull(hints.city());
        }
        return new ParsedLocation(true, city, state, "US", remote, confidence);
    }

    // ---------------------------------------------------------------- segment classification

    private List<Segment> classifyAll(String raw) {
        var out = new ArrayList<Segment>();
        if (raw == null || raw.isBlank()) return out;
        for (String part : SPLIT.split(raw.trim())) {
            if (!part.isBlank()) out.add(classify(part.trim()));
        }
        return out;
    }

    Segment classify(String segment) {
        String seg = DC.matcher(segment).replaceAll("DC");
        boolean remote = REMOTE.matcher(seg).find();

        // A country in parentheses decides on its own: "Remote (Canada)", "Remote (US)".
        Matcher pm = PARENS.matcher(seg);
        while (pm.find()) {
            String inner = pm.group(1);
            if (US_MARKER.matcher(inner).find()) return new Segment(Verdict.US, null, null, remote);
            if (FOREIGN.matcher(inner).find() || FOREIGN_CODE.matcher(", " + inner).find()
                    || FOREIGN_CODE.matcher(inner).find()) {
                return new Segment(Verdict.FOREIGN, null, null, remote);
            }
        }
        String base = PARENS.matcher(seg).replaceAll(" ").replaceAll("\\s+", " ").trim();

        // "City, ST" / "City, ST 94105" / "City, State" — the strongest signal.
        Matcher m = CITY_STATE_CODE.matcher(base);
        if (m.matches()) {
            String code = m.group(2).toUpperCase(Locale.ROOT);
            String city = m.group(1).trim();
            String rest = m.group(3);
            boolean restForeign = rest != null && (FOREIGN.matcher(rest).find() || FOREIGN_CODE.matcher(rest).find());
            // "Toronto, CA" uses CA for Canada; "Dublin, CA" is California.
            boolean canadaCa = code.equals("CA") && CANADIAN_CITIES.contains(city.toLowerCase(Locale.ROOT));
            if (STATE_CODES.contains(code) && !restForeign && !canadaCa) {
                return new Segment(Verdict.US, cleanCity(city), code, remote);
            }
        }
        m = CITY_STATE_NAME.matcher(base);
        if (m.matches()) {
            String rest = m.group(3);
            if (rest == null || !(FOREIGN.matcher(rest).find() || FOREIGN_CODE.matcher(rest).find())) {
                return new Segment(Verdict.US, cleanCity(m.group(1)), stateCode(m.group(2)), remote);
            }
        }

        // Token scan. US place names are blanked out before the foreign scan so "New Mexico" != Mexico.
        String city = null, state = null;
        boolean strongUs = US_MARKER.matcher(base).find();
        String scan = base;

        Matcher sm = STATE_NAME.matcher(scan);
        if (sm.find()) {
            state = stateCode(sm.group(1));
            strongUs = true;
        }
        Matcher cm = US_CITY.matcher(scan);
        if (cm.find()) {
            String[] hit = US_CITIES.get(cm.group(1).toLowerCase(Locale.ROOT));
            city = hit[0];
            state = hit[1];
        }
        scan = US_CITY.matcher(STATE_NAME.matcher(scan).replaceAll(" ")).replaceAll(" ");
        boolean foreign = FOREIGN.matcher(scan).find() || FOREIGN_CODE.matcher(scan).find();

        if (strongUs) return new Segment(Verdict.US, city, state, remote);
        if (city != null) {
            // A bare city name loses to an explicit foreign marker: "Cambridge, UK", "Portland, England".
            return foreign ? new Segment(Verdict.FOREIGN, null, null, remote) : new Segment(Verdict.US, city, state, remote);
        }
        if (foreign) return new Segment(Verdict.FOREIGN, null, null, remote);
        // "Remote, Global" / "Remote - Americas": open to US-based candidates.
        if (remote && OPEN_REGION.matcher(base).find()) return new Segment(Verdict.REMOTE_ONLY, null, null, true);
        if (REMOTE_ONLY.matcher(base.replaceAll("[^A-Za-z% ]", " ").replaceAll("\\s+", " ").trim()).matches()) {
            return new Segment(Verdict.REMOTE_ONLY, null, null, true);
        }
        return new Segment(Verdict.UNKNOWN, null, null, remote);
    }

    // ---------------------------------------------------------------- helpers

    /** "US", "USA", "United States" -> "US"; other non-blank values upper-cased; blank -> null. */
    static String normalizeCountry(String country) {
        if (country == null || country.isBlank()) return null;
        String c = country.trim().toUpperCase(Locale.ROOT).replace(".", "");
        return switch (c) {
            case "US", "USA", "UNITED STATES", "UNITED STATES OF AMERICA" -> "US";
            default -> c;
        };
    }

    /** "NY", "ny", "New York" -> "NY"; unknown -> null. */
    static String stateCode(String region) {
        if (region == null || region.isBlank()) return null;
        String r = region.trim();
        if (r.length() == 2 && STATE_CODES.contains(r.toUpperCase(Locale.ROOT))) return r.toUpperCase(Locale.ROOT);
        return STATE_NAMES.get(r.toLowerCase(Locale.ROOT));
    }

    private static String cleanCity(String city) {
        String c = city.replaceAll("(?i)\\b(hq|headquarters|office|remote|hybrid|onsite|on-site)\\b", " ")
                .replaceAll("^[\\s\\-–—:,]+|[\\s\\-–—:,]+$", "").replaceAll("\\s+", " ");
        if (c.isEmpty()) return null;
        String[] known = US_CITIES.get(c.toLowerCase(Locale.ROOT));
        return known != null ? known[0] : c;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** Regex alternation, longest first so "south san francisco" wins over "san francisco". */
    private static String alternation(java.util.Collection<String> words) {
        return words.stream().sorted((a, b) -> b.length() - a.length()).map(Pattern::quote)
                .collect(Collectors.joining("|"));
    }
}
