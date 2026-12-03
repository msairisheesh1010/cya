package com.cya.pipeline;

import com.cya.pipeline.LocationParser.Hints;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Cases are real location strings seen on Greenhouse / Lever / Ashby boards. */
class LocationParserTest {

    private final LocationParser parser = new LocationParser();

    @ParameterizedTest(name = "{0} -> {1}, {2}")
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "San Francisco, CA                       | San Francisco | CA",
            "South San Francisco, CA                 | South San Francisco | CA",
            "New York, NY (HQ)                       | New York | NY",
            "New York, NY 10001                      | New York | NY",
            "Washington, D.C.                        | Washington | DC",
            "Austin, Texas                           | Austin | TX",
            "Seattle, WA, United States              | Seattle | WA",
            "Seattle, San Francisco, New York City   | Seattle | WA",
            "Chicago                                 | Chicago | IL",
            "NYC                                     | New York | NY",
            "SF Bay Area                             | San Francisco | CA",
            "Dublin, CA                              | Dublin | CA",
            "Vancouver, WA                           | Vancouver | WA",
            "Cambridge, MA                           | Cambridge | MA",
            "Palo Alto, CA; London, United Kingdom   | Palo Alto | CA",
            "London, UK; Denver, CO                  | Denver | CO",
            "Hybrid - Boston, MA                     | Boston | MA",
            "Albuquerque, New Mexico                 | Albuquerque | NM",
            "California                              | -  | CA",
    })
    void usCityAndState(String raw, String city, String state) {
        var loc = parser.parse(raw.trim());
        assertThat(loc.us()).as("us").isTrue();
        assertThat(loc.city()).isEqualTo(city == null ? null : city.trim());
        assertThat(loc.state()).isEqualTo(state.trim());
        assertThat(loc.country()).isEqualTo("US");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "US", "USA", "United States", "U.S.", "US-Remote", "US Remote", "Remote - US", "Remote (US)",
            "Remote, USA", "United States - Remote", "US / Canada", "Remote: US & Canada", "Remote - US or Canada",
            "North America", "Remote (United States)"})
    void usWithoutCity(String raw) {
        var loc = parser.parse(raw);
        assertThat(loc.us()).isTrue();
        assertThat(loc.country()).isEqualTo("US");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "London, UK", "London", "Dublin", "Dublin, Ireland", "Toronto, ON", "Toronto, Canada", "Toronto, CA",
            "Remote (Canada)", "Remote - Canada", "Canada", "Bengaluru", "Bangalore, India", "Singapore, Singapore",
            "Seoul, South Korea", "Mexico City", "Stockholm, SWE", "Berlin, Germany", "Remote - EMEA", "Remote, APAC",
            "Bangalore, India - Remote", "Mexico City - Mexico", "Remote, Japan",
            "Cambridge, UK", "Vancouver, BC", "Tel Aviv", "Sydney, Australia", "Amsterdam"})
    void foreign(String raw) {
        assertThat(parser.parse(raw).us()).as(raw).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"N/A", "LOCATION", "Hybrid", "In-Office", ""})
    void unknownIsNotUs(String raw) {
        assertThat(parser.parse(raw).us()).isFalse();
    }

    @Test
    void nullIsNotUs() {
        assertThat(parser.parse(null).us()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Remote", "Fully Remote", "Anywhere", "Remote-First", "Remote, Global", "Remote, AMER",
            "Remote - Worldwide", "Remote (Americas)"})
    void bareRemoteIsAssumedUsEligible(String raw) {
        var loc = parser.parse(raw);
        assertThat(loc.us()).isTrue();
        assertThat(loc.remote()).isTrue();
    }

    @Test
    void bareRemoteWithForeignCountryHintIsNotUs() {
        assertThat(parser.parse("Remote", new Hints("GB", null, null, null)).us()).isFalse();
    }

    @Test
    void remoteFlag() {
        assertThat(parser.parse("Remote - US").remote()).isTrue();
        assertThat(parser.parse("San Francisco, CA").remote()).isFalse();
        // Remote applies to Canada only, so the US job is not remote.
        assertThat(parser.parse("New York, NY; Remote (Canada)").remote()).isFalse();
    }

    @Test
    void fallbackTextUsedWhenMainTextIsUseless() {
        var loc = parser.parse("N/A", new Hints(null, null, null, "US"));
        assertThat(loc.us()).isTrue();
    }

    @Test
    void fallbackIgnoredWhenMainTextIsForeign() {
        assertThat(parser.parse("Dublin", new Hints(null, null, null, "US")).us()).isFalse();
    }

    @Test
    void structuredUsCountryWinsAndSuppliesState() {
        var loc = parser.parse("HQ", new Hints("United States", "Texas", "Austin", null));
        assertThat(loc.us()).isTrue();
        assertThat(loc.state()).isEqualTo("TX");
        assertThat(loc.city()).isEqualTo("Austin");
    }

    @Test
    void usTextBeatsForeignCountryHint() {
        // Lever's country is for the primary location; another listed location may be in the US.
        assertThat(parser.parse("London, United Kingdom; New York, NY", new Hints("GB", null, null, null)).us())
                .isTrue();
    }

    // ---------------------------------------------------------------- location confidence

    @ParameterizedTest
    @ValueSource(strings = {"San Francisco, CA", "Seattle, San Francisco, New York City", "California", "US",
            "United States - Remote", "Remote (US)", "US / Canada", "Washington, D.C.", "London, UK; Denver, CO"})
    void namedUsPlaceIsExplicit(String raw) {
        assertThat(parser.parse(raw).confidence()).isEqualTo(LocationConfidence.US_EXPLICIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Remote", "Fully Remote", "Anywhere", "Remote, Global", "Remote, AMER",
            "Remote - Worldwide"})
    void bareOrOpenRegionRemoteIsUnspecified(String raw) {
        assertThat(parser.parse(raw).confidence()).isEqualTo(LocationConfidence.REMOTE_UNSPECIFIED);
    }

    @Test
    void usPlaceWinsOverRemoteInTheSameListing() {
        assertThat(parser.parse("Remote; Austin, TX").confidence()).isEqualTo(LocationConfidence.US_EXPLICIT);
    }

    @Test
    void greenhouseOfficeFallbackIsFromOffice() {
        var loc = parser.parse("N/A", new Hints(null, null, null, "US"));
        assertThat(loc.confidence()).isEqualTo(LocationConfidence.US_FROM_OFFICE);
        assertThat(parser.parse("LOCATION", new Hints(null, null, null, "New York; London")).confidence())
                .isEqualTo(LocationConfidence.US_FROM_OFFICE);
    }

    @Test
    void officeFallbackThatIsOnlyRemoteIsUnspecified() {
        assertThat(parser.parse("N/A", new Hints(null, null, null, "Remote")).confidence())
                .isEqualTo(LocationConfidence.REMOTE_UNSPECIFIED);
    }

    @Test
    void usableMainTextIgnoresOfficesForConfidence() {
        assertThat(parser.parse("Chicago", new Hints(null, null, null, "US")).confidence())
                .isEqualTo(LocationConfidence.US_EXPLICIT);
    }

    @Test
    void structuredUsCountryIsExplicitEvenWithBareRemoteText() {
        assertThat(parser.parse("Remote", new Hints("US", null, null, null)).confidence())
                .isEqualTo(LocationConfidence.US_EXPLICIT);
        assertThat(parser.parse("HQ", new Hints("USA", "NY", null, null)).confidence())
                .isEqualTo(LocationConfidence.US_EXPLICIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"London, UK", "Remote (Canada)", "Remote, APAC", "N/A"})
    void nonUsHasNoConfidence(String raw) {
        assertThat(parser.parse(raw).confidence()).isNull();
    }

    @Test
    void stateCodeHelpers() {
        assertThat(LocationParser.stateCode("ny")).isEqualTo("NY");
        assertThat(LocationParser.stateCode("New York")).isEqualTo("NY");
        assertThat(LocationParser.stateCode("Ontario")).isNull();
        assertThat(LocationParser.normalizeCountry("U.S.A.")).isEqualTo("US");
    }
}
