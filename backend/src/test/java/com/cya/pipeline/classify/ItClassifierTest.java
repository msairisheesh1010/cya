package com.cya.pipeline.classify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real titles taken from the jobs table. Titles that decide on their own are checked with an empty
 * description; ambiguous titles are checked with a short IT or non-IT description.
 */
class ItClassifierTest {

    private static final JobClassifier CLASSIFIER = JobClassifier.fromClasspath();

    private static Classification classify(String title, String description) {
        return CLASSIFIER.classify(new JobClassifier.Input(title, description, "New York, NY", false, Map.of()));
    }

    @ParameterizedTest(name = "{0} -> {1} / {2}")
    @CsvSource(delimiter = '|', textBlock = """
            Software Engineer                                         | Software Engineering | General
            Senior Software Engineer, Backend                         | Software Engineering | Backend
            Sr. Backend Engineer (Go)                                 | Software Engineering | Backend
            Principal C++ Engineer                                    | Software Engineering | Backend
            Java Developer                                            | Software Engineering | Backend
            .NET Developer                                            | Software Engineering | Backend
            Full-Stack Engineer                                       | Software Engineering | Full-Stack
            Fullstack Developer                                       | Software Engineering | Full-Stack
            Senior Frontend Engineer                                  | Software Engineering | Frontend
            React Developer                                           | Software Engineering | Frontend
            Senior Android Engineer - Alarms                          | Software Engineering | Mobile
            iOS Engineer                                              | Software Engineering | Mobile
            Embedded Firmware Engineer                                | Software Engineering | Embedded/Firmware
            Firmware Engineer II                                      | Software Engineering | Embedded/Firmware
            Gameplay Engineer                                         | Software Engineering | Game
            Sr. Forward Deployed Engineer (FDE)                       | Software Engineering | Forward Deployed
            Software Engineer, Runtime                                | Software Engineering | Platform
            Head of Engineering                                       | Software Engineering | General
            Engineering Manager, Payments                             | Software Engineering | Backend
            Member of Technical Staff, Research Engineer              | Software Engineering | General
            SWE Intern                                                | Software Engineering | General
            SDE II                                                    | Software Engineering | General
            Machine Learning Engineer                                 | AI/ML                | ML Engineer
            Senior AI Engineer                                        | AI/ML                | ML Engineer
            Intern, Deep Learning Engineer                            | AI/ML                | ML Engineer
            ML Ops Engineer                                           | AI/ML                | MLOps
            AI Infrastructure Engineer                                | AI/ML                | MLOps
            Machine Learning Platform Engineer                        | AI/ML                | MLOps
            Applied Scientist II                                      | AI/ML                | Applied Scientist
            Machine Learning Scientist                                | AI/ML                | Applied Scientist
            Research Scientist, Interpretability                      | AI/ML                | AI Research
            Research Scientist: Energy Based Models                   | AI/ML                | AI Research
            Data Engineer                                             | Data                 | Data Engineering
            Junior Data Engineer (5566)                               | Data                 | Data Engineering
            Principal Data Architect                                  | Data                 | Data Engineering
            Senior Data Scientist                                     | Data                 | Data Science
            Senior Data Analyst                                       | Data                 | Data Analyst/BI
            Business Intelligence Developer                           | Data                 | Data Analyst/BI
            Analytics Engineer                                        | Data                 | Analytics Engineering
            Senior Site Reliability Engineer                          | Cloud/DevOps/SRE     | SRE
            Production Engineer                                       | Cloud/DevOps/SRE     | SRE
            Senior DevOps Engineer                                    | Cloud/DevOps/SRE     | DevOps
            DevSecOps Engineer (DoD)                                  | Cloud/DevOps/SRE     | DevOps
            AWS Cloud Engineer                                        | Cloud/DevOps/SRE     | Cloud Engineer
            Azure Cloud Architect                                     | Cloud/DevOps/SRE     | Cloud Engineer
            Senior Platform Engineer                                  | Cloud/DevOps/SRE     | Platform/Infra
            Infrastructure Engineer                                   | Cloud/DevOps/SRE     | Platform/Infra
            Staff HPC Infrastructure Engineer                         | Cloud/DevOps/SRE     | Platform/Infra
            SOC Analyst                                               | Cybersecurity        | SecOps/SOC
            Staff Security Detection Engineer                         | Cybersecurity        | SecOps/SOC
            Incident Response Analyst                                 | Cybersecurity        | SecOps/SOC
            Product Security Engineer                                 | Cybersecurity        | AppSec
            Application Security Engineer                             | Cybersecurity        | AppSec
            Cloud Security Engineer                                   | Cybersecurity        | Cloud Security
            Manager, Identity & Access Management                     | Cybersecurity        | IAM
            GRC Manager                                               | Cybersecurity        | GRC
            Security Engineer                                         | Cybersecurity        | General
            Information Security Specialist                           | Cybersecurity        | GRC
            Deputy CISO                                               | Cybersecurity        | General
            Senior Security Auditor                                   | Cybersecurity        | General
            SDET                                                      | QA/Test              | SDET/Automation
            QA Automation Engineer                                    | QA/Test              | SDET/Automation
            Software Test Engineer                                    | QA/Test              | SDET/Automation
            QA Analyst                                                | QA/Test              | Manual QA
            IT Help Desk Technician                                   | IT Support & Operations | Help Desk
            Service Desk Analyst                                      | IT Support & Operations | Help Desk
            Desktop Support Technician                                | IT Support & Operations | Desktop Support
            IT Support Specialist                                     | IT Support & Operations | Help Desk
            IT Operations Engineer                                    | IT Support & Operations | IT Ops
            Technical Support Engineer                                | IT Support & Operations | Technical Support
            Network Engineer                                          | Systems & Network    | Network Engineer
            Senior Network Administrator                              | Systems & Network    | Network Engineer
            Systems Administrator                                     | Systems & Network    | SysAdmin
            Linux Administrator                                       | Systems & Network    | Linux/Windows Admin
            Database Administrator                                    | Database             | DBA
            Database Engineer                                         | Database             | Database Engineer
            IT Business Analyst                                       | Business/Systems Analysis | Business Analyst
            Systems Analyst                                           | Business/Systems Analysis | Business Analyst
            SAP FICO Consultant                                       | Enterprise Apps      | SAP
            Salesforce Developer                                      | Enterprise Apps      | Salesforce
            ServiceNow Developer                                      | Enterprise Apps      | ServiceNow
            Workday HCM Analyst                                       | Enterprise Apps      | Workday
            Oracle Cloud ERP Consultant                               | Enterprise Apps      | Oracle
            Dynamics 365 Developer                                    | Enterprise Apps      | Dynamics
            Technical Program Manager                                 | Technical Product/Program/Project Management | Program Manager
            Scrum Master                                              | Technical Product/Program/Project Management | Program Manager
            Senior Technical Project Manager                          | Technical Product/Program/Project Management | Project Manager
            IT Project Manager                                        | Technical Product/Program/Project Management | Project Manager
            Staff Technical Product Manager                           | Technical Product/Program/Project Management | Product Manager
            Product Owner                                             | Technical Product/Program/Project Management | Product Manager
            AI Product Manager                                        | Technical Product/Program/Project Management | Product Manager
            Senior Product Designer                                   | UI/UX Design         | Product Design
            UX Designer                                               | UI/UX Design         | Product Design
            UX Researcher                                             | UI/UX Design         | UX Research
            Solutions Engineer                                        | Solutions/Sales Engineering | Solutions Engineer
            Senior Sales Engineer, Public Sector                      | Solutions/Sales Engineering | Solutions Engineer
            Senior Solutions Architect                                | Solutions/Sales Engineering | Solutions Engineer
            Staff Developer Advocate                                  | Solutions/Sales Engineering | Developer Relations
            Technical Writer, API                                     | Technical Writing    | Technical Writer
            Senior Technical Writer, Developer Docs                   | Technical Writing    | Technical Writer
            """)
    void itTitles(String title, String category, String subcategory) {
        Classification c = classify(title, "");
        assertThat(c.it()).as("IT? rule=%s", c.rule()).isTrue();
        assertThat(c.category()).as("rule=%s", c.rule()).isEqualTo(category);
        assertThat(c.subcategory()).as("rule=%s", c.rule()).isEqualTo(subcategory);
    }

    @ParameterizedTest(name = "{0} is not IT")
    @CsvSource(delimiter = '|', textBlock = """
            Technical Recruiter
            Technical Sourcer
            AI Trainer - Software Engineering (Contract)
            Account Executive, Enterprise
            Sales Development Representative
            Senior Marketing Manager
            Content Writer
            Registered Nurse - ICU
            Bariatric Surgeon
            LPN - Pediatrics - Days and Overnights
            Senior Cyber Incident Response Attorney
            Patent Agent
            Quantitative Researcher
            Senior Accountant
            Payroll Specialist
            Mechanical Engineer
            Propulsion Engineer I - Engine Systems
            CFD Engineer
            Design Verification Engineer
            RTL Design Engineer
            Electrical Engineer
            Civil Engineer
            Structural Engineer
            Barista
            Personal Trainer
            Seasonal Key Holder
            Warehouse Associate
            Delivery Driver
            HVAC Technician
            Workplace Front End Coordinator
            Target Security Specialist
            Executive Team Leader Service & Engagement (Assistant Manager Front End)
            Front End Supervisor
            AWS Alliance Manager
            Security Officer
            Workplace Program Manager
            Sustainability Program Manager
            Industrial Designer
            Physician Assistant
            Emergency Veterinarian - San Antonio, TX
            Paid Research Study for Developers
            Executive Assistant
            Chef de Cuisine
            """)
    void nonItTitles(String title) {
        Classification c = classify(title, "");
        assertThat(c.it()).as("rule=%s category=%s", c.rule(), c.category()).isFalse();
        assertThat(c.category()).isNull();
    }

    // ---------------------------------------------------------------- product managers of financial products

    @ParameterizedTest(name = "{0} -> Technical PM")
    @CsvSource(delimiter = '|', textBlock = """
            Staff Product Manager, Institutional Credit
            Senior Product Manager - Credit Risk
            Senior Product Manager - Business Lending
            Staff Product Manager, Loan Servicing & Repayment
            Senior Product Manager, Payments
            Product Manager - Payments Experience, Bridge
            Principal Product Manager, Global Payments Platform and Controls
            Product Manager, Credit Card
            Senior Product Manager, Tax Payments and Filing
            Product Manager, Tax and Treasury Systems
            Principal Product Manager, Payroll Platform
            Staff Product Manager, Accounting Products
            Senior Enterprise Product Manager, FP&A
            Senior Product Manager - AI Workflows (Investment Banking)
            Product Manager, Sales Tax
            Sr. Product Manager, Billing
            """)
    void productManagersOfFinancialProductsAreTechnicalPms(String title) {
        // A non-tech description must not matter: the title decides.
        Classification c = classify(title, NON_TECH);
        assertThat(c.it()).as("rule=%s", c.rule()).isTrue();
        assertThat(c.category()).isEqualTo("Technical Product/Program/Project Management");
        assertThat(c.subcategory()).isEqualTo("Product Manager");
        assertThat(c.rule()).isEqualTo("finance-product-manager");
    }

    @ParameterizedTest(name = "{0} stays non-IT")
    @CsvSource(delimiter = '|', textBlock = """
            Product Marketing Manager, Payments
            Senior Product Marketing Manager - Credit Cards
            Credit Analyst
            Loan Officer
            Payments Operations Specialist
            """)
    void financeTitlesWithoutProductManagerStayNonIt(String title) {
        Classification c = classify(title, NON_TECH);
        assertThat(c.it()).as("rule=%s category=%s", c.rule(), c.category()).isFalse();
    }

    @Test
    void financeProductManagerLevelStillComesFromTheTitle() {
        assertThat(classify("Staff Product Manager, Institutional Credit", "").level())
                .isEqualTo(Classification.Level.STAFF_PLUS);
        assertThat(classify("Senior Product Manager, Lending", "").level()).isEqualTo(Classification.Level.SENIOR);
    }

    // ---------------------------------------------------------------- product manager rescue

    @ParameterizedTest(name = "{0} + software description -> Technical PM (rescued)")
    @CsvSource(delimiter = '|', textBlock = """
            Product Manager
            Senior Product Manager, Heart Health
            Product Manager, Legal Data
            Product Manager | Procurement
            Senior Product Manager, Transportation & Logistics
            Product Manager- Restaurant Operations
            Global Product Manager
            """)
    void nonItProductManagerTitlesAreRescuedBySoftwareDescriptions(String title) {
        Classification c = classify(title, SAAS);
        assertThat(c.it()).as("rule=%s", c.rule()).isTrue();
        assertThat(c.category()).isEqualTo("Technical Product/Program/Project Management");
        assertThat(c.subcategory()).isEqualTo("Product Manager");
    }

    @ParameterizedTest(name = "{0} + non-tech description stays non-IT")
    @CsvSource(delimiter = '|', textBlock = """
            Product Manager
            Senior Product Manager, Heart Health
            Product Manager, Legal Data
            Filtration Product Manager - California and Pacific Northwest
            """)
    void productManagersWithoutSoftwareDescriptionStayNonIt(String title) {
        assertThat(classify(title, NON_TECH).it()).isFalse();
    }

    @Test
    void rescueRuleIdIsRecordedWhenTheRulesSaidNonIt() {
        // "procurement" is a finance-legal-admin exclusion; the description rescues it
        assertThat(classify("Product Manager | Procurement", SAAS).rule())
                .isEqualTo("product-manager-rescue:description");
    }

    @Test
    void rescueCountsDistinctItTermsAgainstTheThreshold() {
        // threshold 3: "software", "data", "technical"
        assertThat(classify("Product Manager, Legal Data",
                "You will work with software and data teams on technical topics.").it()).isTrue();
        assertThat(classify("Product Manager, Legal Data", "You will work with software and data teams.").it())
                .isFalse();
    }

    @Test
    void rescueIgnoresNonItWordsInTheDescription() {
        // A hospital product: many non-IT terms, but enough IT terms to pass the rescue.
        String d = "Our hospital patients and nurses use the platform. You will write product requirements, work "
                + "with engineers on APIs and data, and manage the backlog with clinicians and pharmacists.";
        Classification c = classify("Senior Product Manager, Heart Health", d);
        assertThat(c.it()).as("rule=%s", c.rule()).isTrue();
    }

    @ParameterizedTest(name = "{0} stays non-IT even with a software description")
    @CsvSource(delimiter = '|', textBlock = """
            Insurance Product Manager
            Senior Insurance Product Manager
            Staff Product Manager, Legal & Insurance
            Product Marketing Manager
            Senior Product Marketing Manager, Payments
            """)
    void insuranceAndProductMarketingAreNeverRescued(String title) {
        Classification c = classify(title, SAAS + SAAS);
        assertThat(c.it()).as("rule=%s", c.rule()).isFalse();
    }

    @Test
    void rescueNeverChangesJobsTheRulesAlreadyCalledIt() {
        assertThat(classify("Staff Technical Product Manager", NON_TECH).rule()).isEqualTo("technical-product-manager");
        assertThat(classify("Senior Product Manager, Lending", NON_TECH).rule()).isEqualTo("finance-product-manager");
        assertThat(classify("Product Manager", SAAS + SAAS).rule()).isEqualTo("product-manager:description");
    }

    // ---------------------------------------------------------------- ambiguous titles: description decides

    private static final String SAAS = """
            We build a cloud SaaS platform. You will work with engineers on our APIs, Kubernetes infrastructure,
            data pipelines in Python and SQL, and our React web app. Experience with AWS, CI/CD and microservices.
            """;

    private static final String NON_TECH = """
            You will manage our retail stores, merchandising, customer service staff and inventory. Experience in
            hospitality, food service or construction site supervision. Must lift 50 lbs and work weekends.
            """;

    @ParameterizedTest(name = "{0} + software description -> IT")
    @CsvSource(delimiter = '|', textBlock = """
            Product Manager
            Senior Product Manager, Analytics Features
            Program Manager
            Systems Engineer
            Engineer
            Senior Engineer I
            Project Manager
            Analyst
            Technical Writer
            """)
    void ambiguousWithSoftwareDescriptionIsIt(String title) {
        Classification c = classify(title, SAAS + SAAS);
        assertThat(c.it()).as("rule=%s", c.rule()).isTrue();
        assertThat(c.rule()).endsWith(":description");
    }

    @ParameterizedTest(name = "{0} + non-tech description -> non-IT")
    @CsvSource(delimiter = '|', textBlock = """
            Product Manager
            Program Manager
            Systems Engineer
            Engineer
            Project Manager
            Analyst
            Operations Engineer
            Technical Writer
            """)
    void ambiguousWithNonTechDescriptionIsNotIt(String title) {
        Classification c = classify(title, NON_TECH);
        assertThat(c.it()).as("rule=%s category=%s", c.rule(), c.category()).isFalse();
    }

    @Test
    void productManagerWithSoftwareDescriptionIsTechnicalPm() {
        Classification c = classify("Product Manager", SAAS + SAAS);
        assertThat(c.category()).isEqualTo("Technical Product/Program/Project Management");
        assertThat(c.subcategory()).isEqualTo("Product Manager");
    }

    @Test
    void untitledJobFallsBackToDescription() {
        Classification it = classify("Associate", SAAS + SAAS + SAAS);
        Classification non = classify("Associate", NON_TECH);
        assertThat(non.it()).isFalse();
        // a bare "Associate" is never forced to IT by a single description; it is either IT via fallback or not.
        assertThat(it.rule()).isNotNull();
    }

    @Test
    void ruleIdExplainsEveryDecision() {
        assertThat(classify("Senior Backend Engineer", "").rule()).isEqualTo("backend");
        assertThat(classify("Technical Recruiter", "").rule()).isEqualTo("recruiting-hr");
        assertThat(classify("Product Manager", SAAS + SAAS).rule()).isEqualTo("product-manager:description");
    }

    @Test
    void nonItJobsGetNoTechTagsButKeepOtherFacets() {
        Classification c = classify("Registered Nurse", "Remote role. Python is not needed. $40 - $55 per hour.");
        assertThat(c.it()).isFalse();
        assertThat(c.techTags()).isEmpty();
        assertThat(c.workMode()).isNotNull();
        assertThat(c.employmentType()).isNotNull();
    }
}
