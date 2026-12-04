package com.cya.adapters;

import java.time.Instant;
import java.util.Map;

/**
 * A job exactly as one source describes it, before normalization.
 *
 * @param externalId      the source's own id; may be null, then the canonical URL hash is used
 * @param locationRaw     free-text location(s); multiple locations joined with "; "
 * @param descriptionHtml HTML (or plain text) description, may be null
 * @param postedAt        the company's own posting/publish time if given (can be stale or reposted)
 * @param salaryRaw       human-readable salary text if given, e.g. "$120K – $150K"
 * @param extra           structured hints, keys in {@link Extra}
 */
public record RawJob(String externalId, String title, String url, String locationRaw, String descriptionHtml,
                     Instant postedAt, String salaryRaw, Map<String, String> extra) {

    public RawJob {
        extra = extra == null ? Map.of() : Map.copyOf(extra);
    }

    public String extra(String key) {
        return extra.get(key);
    }

    /** Well-known keys of {@link #extra}. Adapters set whatever their source provides. */
    public static final class Extra {
        /** ISO-3166 alpha-2 or a country name, e.g. "US", "USA", "United States", "GB". */
        public static final String COUNTRY = "country";
        /** State/region code or name of the primary location, e.g. "NY". */
        public static final String REGION = "region";
        /** City of the primary location. */
        public static final String CITY = "city";
        /** REMOTE / HYBRID / ONSITE when the source states it explicitly. */
        public static final String WORK_MODE = "workMode";
        /** Extra location text to use only when the main location is unusable (e.g. Greenhouse offices). */
        public static final String LOCATION_FALLBACK = "locationFallback";
        public static final String SALARY_MIN = "salaryMin";
        public static final String SALARY_MAX = "salaryMax";
        public static final String SALARY_CURRENCY = "salaryCurrency";
        /** YEAR / MONTH / HOUR. */
        public static final String SALARY_INTERVAL = "salaryInterval";
        public static final String DEPARTMENT = "department";
        /** The ATS's employment type as given: Lever commitment ("Full-time"), Ashby employmentType ("FullTime"). */
        public static final String EMPLOYMENT_TYPE = "employmentType";
        /** Human-readable salary summary from the ATS (RawJob.salaryRaw), e.g. "$150K – $200K • Offers Equity". */
        public static final String SALARY_TEXT = "salaryText";
        /** Company name as the ATS displays it (Greenhouse company_name); used to name discovered boards. */
        public static final String COMPANY_NAME = "companyName";
        /**
         * Set to "true" when the adapter did not fetch this job's detail (so description and detail-only fields
         * are missing). The pipeline then keeps what is stored instead of overwriting it with nothing.
         */
        public static final String DETAIL_PENDING = "detailPending";
        /**
         * The job's fields as the <em>list</em> call gives them (title, location text, path...), identical whether
         * or not the detail was fetched. Hashed into jobs.list_hash to tell whether a job changed without
         * fetching its detail. Leave out anything that changes by itself ("Posted 3 Days Ago").
         */
        public static final String LIST_SIGNATURE = "listSignature";
        /**
         * The job family facet value the job was listed under (full syncs read one family at a time). Used once,
         * to learn which families hold IT jobs; never stored, so it can't make a job look changed.
         */
        public static final String FAMILY_FACET = "familyFacet";
        public static final String FAMILY_ID = "familyId";
        public static final String FAMILY_NAME = "familyName";

        private Extra() {}
    }
}
