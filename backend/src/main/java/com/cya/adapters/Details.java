package com.cya.adapters;

/**
 * What the poller already knows about a source's jobs, for adapters whose platform needs one request per job
 * to get the description (Workday, Oracle, iCIMS, SuccessFactors, SmartRecruiters, Jobvite, BambooHR).
 * The pipeline decides; adapters only ask. A job without a fetched detail is still returned (list fields only,
 * description null) so it is counted as listed and its stored description is kept.
 */
public interface Details {

    /** The job is already stored for this source. Adapters with forced newest-first ordering stop paging on it. */
    boolean known(String externalId);

    /**
     * Fetch this job's detail now? True for new postings (always), for stored jobs whose list fields changed,
     * and for the baseline backlog within the per-poll budget; false for jobs already stored with a description
     * and for titles that are clearly not IT.
     *
     * @param listSignature the same value the adapter puts in RawJob.Extra.LIST_SIGNATURE (may be null)
     */
    boolean want(String externalId, String title, String listSignature);

    /** Every detail, nothing known: for tests and one-off fetches. */
    Details ALL = new Details() {
        public boolean known(String id) {
            return false;
        }

        public boolean want(String id, String title, String sig) {
            return true;
        }
    };

    /** No details at all: light fetches (validating a newly detected board) only need the list. */
    Details NONE = new Details() {
        public boolean known(String id) {
            return false;
        }

        public boolean want(String id, String title, String sig) {
            return false;
        }
    };
}
