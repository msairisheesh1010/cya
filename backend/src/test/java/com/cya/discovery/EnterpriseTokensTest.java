package com.cya.discovery;

import com.cya.adapters.SourceType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EnterpriseTokensTest {

    @ParameterizedTest(name = "{1} -> {2}")
    @CsvSource(delimiter = '|', textBlock = """
            WORKDAY         | https://capitalone.wd12.myworkdayjobs.com/en-US/Capital_One/job/Richmond-VA/Senior-Engineer_R1     | workday:capitalone/capital_one
            WORKDAY         | https://pru.wd5.myworkdayjobs.com/Careers                                                         | workday:pru/careers
            WORKDAY         | https://acme.wd1.myworkdayjobs.com/External/details/Analyst_JR-1?q=x                              | workday:acme/external
            WORKDAY         | https://wd1.myworkdaysite.com/recruiting/acmeco/AcmeCareers/job/Austin/Engineer_R2                | workday:acmeco/acmecareers
            WORKDAY         | https://wd3.myworkdaysite.com/en-US/recruiting/gm/Careers_GM                                      | workday:gm/careers_gm
            ORACLE          | https://jpmc.fa.oraclecloud.com/hcmUI/CandidateExperience/en/sites/CX_1001/job/210512345          | oracle:jpmc.fa.oraclecloud.com/cx_1001
            ORACLE          | https://eluq.fa.us2.oraclecloud.com:443/hcmUI/CandidateExperience/en/sites/CX_2001/requisitions   | oracle:eluq.fa.us2.oraclecloud.com/cx_2001
            ICIMS           | https://careers-acuren.icims.com/jobs/1234/technician/job                                         | icims:careers-acuren.icims.com
            ICIMS           | https://uscareers-acme.icims.com/jobs/search?ss=1                                                 | icims:uscareers-acme.icims.com
            SMARTRECRUITERS | https://jobs.smartrecruiters.com/Visa/744000012345-software-engineer                             | smartrecruiters:visa
            SMARTRECRUITERS | https://careers.smartrecruiters.com/BoschGroup                                                    | smartrecruiters:boschgroup
            JOBVITE         | https://jobs.jobvite.com/acme/job/oAbc123                                                         | jobvite:acme
            WORKABLE        | https://apply.workable.com/acme-inc/j/ABC123/                                                     | workable:acme-inc
            BAMBOOHR        | https://acme.bamboohr.com/careers/123                                                             | bamboohr:acme
            SUCCESSFACTORS  | https://career4.successfactors.com/career?company=AcmeCorpP&career_ns=job_listing&navBarLevel=JOB | sfclassic:career4.successfactors.com/acmecorpp
            SUCCESSFACTORS  | https://career2.successfactors.eu/career?career_ns=job_listing&company=Globex&lang=en_US          | sfclassic:career2.successfactors.eu/globex
            """)
    void extractsTheBoard(SourceType type, String url, String key) {
        assertThat(EnterpriseTokens.extract(type, url)).get().extracting(EnterpriseTokens.Board::key).isEqualTo(key);
    }

    @Test
    void keepsTheConfigTheAdapterNeeds() {
        var b = EnterpriseTokens.extract(SourceType.WORKDAY,
                "https://capitalone.wd12.myworkdayjobs.com/en-US/Capital_One/job/x_R1").orElseThrow();
        assertThat(b.config()).containsEntry("host", "capitalone.wd12.myworkdayjobs.com")
                .containsEntry("tenant", "capitalone").containsEntry("site", "Capital_One"); // site keeps its case
        var sf = EnterpriseTokens.extract(SourceType.SUCCESSFACTORS,
                "https://career4.successfactors.com/career?company=AcmeCorpP").orElseThrow();
        assertThat(sf.config()).containsEntry("classicUrl", "https://career4.successfactors.com/career?company=AcmeCorpP");
    }

    @ParameterizedTest(name = "{0} is not a board")
    @ValueSource(strings = {
            "https://acme.wd1.myworkdayjobs.com/wday/cxs/acme/External/jobs",   // the API, no site page… still fine?
            "https://acme.wd1.myworkdayjobs.com/robots.txt",
            "https://acme.wd1.myworkdayjobs.com/cdn-cgi/l/email-protection",
            "https://www.myworkdayjobs.com/",
            "https://wd5.myworkday.com/wday/drs/outage",
    })
    void workdayInfrastructureIsNotABoard(String url) {
        var b = EnterpriseTokens.extract(SourceType.WORKDAY, url);
        // The cxs API URL does name a real board: it is the one exception
        if (url.contains("/wday/cxs/")) assertThat(b).get().extracting(EnterpriseTokens.Board::key).isEqualTo("workday:acme/external");
        else assertThat(b).isEmpty();
    }

    @ParameterizedTest(name = "{1} is not a board")
    @CsvSource(delimiter = '|', textBlock = """
            ORACLE          | https://acme.fa.us2.oraclecloud.com/fscmUI/faces/FuseWelcome
            ORACLE          | https://acme.fa.us2.oraclecloud.com/hcmUI/CandExpStatic/js/app.js
            ICIMS           | https://www.icims.com/products/
            ICIMS           | https://cdn02.icims.com/a/images.icims.com/x.png
            SMARTRECRUITERS | https://jobs.smartrecruiters.com/
            BAMBOOHR        | https://www.bamboohr.com/pricing
            SUCCESSFACTORS  | https://career4.successfactors.com/career?career_ns=job_listing
            SUCCESSFACTORS  | https://performancemanager4.successfactors.com/login?company=acme
            """)
    void platformPagesAreNotBoards(SourceType type, String url) {
        assertThat(EnterpriseTokens.extract(type, url)).isEmpty();
    }
}
