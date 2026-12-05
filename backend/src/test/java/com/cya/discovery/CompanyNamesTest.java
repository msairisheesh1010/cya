package com.cya.discovery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class CompanyNamesTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = ';', textBlock = """
            Careers at Nutanix | Jobvite ; Nutanix
            Acme Corp Careers ; Acme
            QIC Career Site New ; QIC
            Careers | ActioNet, Inc. ; ActioNet
            Jobs at Globex - Current Openings ; Globex
            Globex - Current Openings ; Globex
            Current Openings at Initech ; Initech
            Hooli Careers | Powered by BambooHR ; Hooli
            Careers | Umbrella Health ; Umbrella Health
            Working at Stark Industries ; Stark Industries
            Wayne Enterprises Job Board ; Wayne Enterprises
            Acme’s Careers ; Acme
            Soylent External Career Site ; Soylent
            """)
    void companyNameFromATitle(String title, String name) {
        assertThat(CompanyNames.fromTitle(title)).isEqualTo(name);
    }

    @ParameterizedTest(name = "{0} says nothing")
    @ValueSource(strings = {"Careers", "Job Search", "Workday", "Candidate Experience", "Careers | Jobvite", "  ",
            "Page Not Found", "Home - Careers"})
    void genericTitlesGiveNoName(String title) {
        assertThat(CompanyNames.fromTitle(title)).isNull();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            001 Prudential Ins Co of America     | Prudential
            Capital One Services, LLC            | Capital One Services
            1000 - Booz Allen Hamilton Inc.      | Booz Allen Hamilton
            Target Corporation                   | Target
            U.S. Bank National Association       | U.S. Bank National Association
            Nike, Inc.                           | Nike
            ABOUT YOU SE & Co. KG                | ABOUT YOU
            Coface SA                            | Coface
            Freshworks                           | Freshworks
            """)
    void organizationNamesLoseCodesAndLegalSuffixes(String org, String name) {
        assertThat(CompanyNames.fromOrganization(org)).isEqualTo(name);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            US_Bank_Careers       | US Bank
            Capital_One           | Capital One
            CapitalOne            | Capital One
            BAH_Jobs              | BAH
            AcmeExternalCareers   | Acme
            """)
    void workdaySiteNames(String site, String name) {
        assertThat(CompanyNames.fromSite(site)).isEqualTo(name);
    }

    @ParameterizedTest(name = "site {0} says nothing")
    @ValueSource(strings = {"External", "Careers", "External_Careers", "en-US", "Search", "Global_Careers"})
    void genericWorkdaySites(String site) {
        assertThat(CompanyNames.fromSite(site)).isNull();
    }

    @Test
    void theFirstUsableCandidateWinsAndTheTenantIsTheFallback() {
        var n = CompanyNames.first(
                CompanyNames.named(CompanyNames.fromOrganization(null), "hiring-org"),
                CompanyNames.named(CompanyNames.fromSite("External"), "site"),
                CompanyNames.named(CompanyNames.fromTenant("tmobile"), "tenant"));
        assertThat(n).isEqualTo(new CompanyNames.Named("Tmobile", "tenant"));
    }

    @Test
    void severalJobsNameTheCompanyByTheWordsTheyShare() {
        assertThat(CompanyNames.commonOrganization(java.util.List.of("AllianceBernstein Investments Taiwan",
                "AllianceBernstein L.P.", "AllianceBernstein Holding L.P."))).isEqualTo("AllianceBernstein");
        assertThat(CompanyNames.commonOrganization(java.util.List.of("Acrisure Midwest Partners Insurance Services",
                "Acrisure, LLC", "Acrisure Southeast Partners"))).isEqualTo("Acrisure");
        assertThat(CompanyNames.commonOrganization(java.util.List.of("0100 Capital One, N.A.", "Capital One Services, LLC")))
                .isEqualTo("Capital One");
        assertThat(CompanyNames.commonOrganization(java.util.List.of("Bank of America", "Bank of the West")))
                .isNull(); // "Bank" alone names no company
        assertThat(CompanyNames.commonOrganization(java.util.List.of("Nike, Inc.", "Nike, Inc."))).isEqualTo("Nike");
        assertThat(CompanyNames.commonOrganization(java.util.List.of("Nike, Inc."))).isEqualTo("Nike");
    }

    @Test
    void yearsAndShortIdsAreKept() {
        assertThat(CompanyNames.fromOrganization("2020 Companies", "2020companies")).isEqualTo("2020 Companies");
        assertThat(CompanyNames.fromOrganization("159 El Carmen Manufacturing Facility")).isEqualTo("El Carmen Manufacturing Facility");
        assertThat(CompanyNames.fromOrganization("0100 Acme Widgets")).isEqualTo("Acme Widgets");
        assertThat(CompanyNames.fromSite("aam-career-site")).isEqualTo("AAM");
        assertThat(CompanyNames.fromTenant("3m")).isEqualTo("3M");
        assertThat(CompanyNames.fromTenant("capitalone")).isEqualTo("Capitalone");
    }

    @Test
    void aPlantAndAnotherSiteShareNothingSoTheSiteNameIsUsed() {
        assertThat(CompanyNames.commonOrganization(java.util.List.of("El Carmen Manufacturing Facility",
                "AAM Three Rivers Manufacturing"))).isNull();
        assertThat(CompanyNames.commonOrganization(java.util.List.of())).isNull();
    }

    @ParameterizedTest(name = "{0} ({1}) -> {2}")
    @CsvSource(delimiter = '|', textBlock = """
            ABOUT YOU SE & Co. KG       | platform   | ABOUT YOU
            Coface SA                   | hiring-org | Coface
            QIC Career Site New         | page-title | QIC
            Stripe                      |            | Stripe
            Acme Holdings, Inc.         |            | Acme Holdings
            3M                          | hiring-org | 3M
            7-Eleven                    | platform   | 7-Eleven
            Capitalone                  | tenant     | Capitalone
            Bank of America             |            | Bank of America
            Bank of America, N.A.       | hiring-org | Bank of America
            The Weather Company         |            | The Weather Company
            Wight & Company             |            | Wight & Company
            Liquid I.V.                 |            | Liquid I.V.
            Seso Inc.,                  |            | Seso
            Graham Capital Management, L.P. |        | Graham Capital Management
            Zip Co Limited              |            | Zip
            Dijital Team Pty Ltd        |            | Dijital Team
            GLC Advisors & Co., LLC     |            | GLC Advisors
            Zone & Co                   |            | Zone & Co
            Fidelity & Guaranty Life Insurance Company | | Fidelity & Guaranty Life Insurance Company
            """)
    void storedNamesAreCleanedAgainWithoutTheNetwork(String name, String source, String expected) {
        assertThat(CompanyNames.recleaned(name, source)).isEqualTo(expected);
    }

    /** Hiring organizations of 3 jobs, as Workday tenants return them (logged during the rename). */
    @ParameterizedTest(name = "{1}")
    @CsvSource(delimiter = ';', textBlock = """
            2020companies ; 2020 Companies, Inc.|2020 Companies, Inc.|2020 Companies, Inc. ; 2020 Companies
            3m ; PAN 3M Panama Pacifico S. de R.L|IND 3M Global Tech Center PVT LTD|USA 3M Company ; 3M
            aampower ; 159 El Carmen Manufacturing Facility|102 American Axle & Manufacturing Inc|800 GKN Driveline Bowling Green Inc. (Ohio) ; NONE
            abglobal ; 266 AllianceBernstein Investments Taiwan Limited|202 AllianceBernstein Investments, Inc.|294 AllianceBernstein Business Services Private Limited ; AllianceBernstein
            abglobal ; 105 AllianceBernstein LP.|105 AllianceBernstein LP.|105 AllianceBernstein LP. ; AllianceBernstein
            abinbev ; 1100 ANHEUSER-BUSCH, LLC|1100 ANHEUSER-BUSCH, LLC|3300 METAL CONTAINER CORP. ; Anheuser-Busch
            acehardware ; Ace Hardware Home Services|Ace Hardware Home Services|Ace Hardware Home Services of New Jersey, LLC ; Ace Hardware Home Services
            acehardware ; Ace Hardware Corporation|Ace Hardware Corporation|Ace Hardware Corporation ; Ace Hardware
            acrisure ; Acrisure Midwest Partners Insurance Services, LLC|Acrisure, LLC|Acrisure, LLC ; Acrisure
            avnet ; Avnet Mexico|Avnet Mexico|Avnet US ; Avnet
            """)
    void workdayTenantsAreNamedByWhatTheirJobsShare(String tenant, String orgs, String expected) {
        assertThat(CompanyNames.commonOrganization(java.util.List.of(orgs.split("\\|")), tenant))
                .isEqualTo(expected.equals("NONE") ? null : expected);
    }
}
