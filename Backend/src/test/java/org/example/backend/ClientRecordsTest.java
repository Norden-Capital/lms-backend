package org.example.backend;

import org.example.backend.entity.Brand;
import org.example.backend.repository.BrandRepository;
import org.example.backend.security.JwtAuthenticationFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The Leads, Abandoned and Failed lists, a client's page and Leads Overview, on a real database. */
@SpringBootTest(properties = "app.leadscout.mode=fake")
@AutoConfigureMockMvc
class ClientRecordsTest {

    private static final AtomicInteger NEXT_ADDRESS = new AtomicInteger(1);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        ApplyTestSupport.database(registry);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired BrandRepository brands;
    @Autowired JdbcTemplate db;
    @Autowired org.example.backend.service.ProvinceBackfill backfill;

    private final String run = UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void brands() {
        for (String domain : new String[] {"recordsone.ca", "recordstwo.ca"}) {
            if (brands.findByDomain(domain).isEmpty()) {
                brands.save(Brand.builder().publicId("BR-" + domain.substring(7, 10).toUpperCase() + "-TEST")
                        .name(domain).email("support@" + domain).domain(domain).active(true).build());
            }
        }
    }

    private static RequestPostProcessor staff(String... permissions) {
        var authorities = new java.util.ArrayList<SimpleGrantedAuthority>();
        authorities.add(new SimpleGrantedAuthority(JwtAuthenticationFilter.SESSION_FULL));
        for (String permission : permissions) authorities.add(new SimpleGrantedAuthority(permission));
        return user("staff").authorities(authorities);
    }

    private String email(String start) {
        return start + "-" + run + "-" + UUID.randomUUID().toString().substring(0, 6) + "@example.com";
    }

    private String stepOne(String domain, String email) throws Exception {
        String body = mvc.perform(post("/api/public/applications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Proxy-Secret", ApplyTestSupport.SECRET)
                        .header("X-Client-IP", "10.2." + (NEXT_ADDRESS.get() % 200) + "." + (NEXT_ADDRESS.getAndIncrement() % 200))
                        .content(json.writeValueAsString(ApplyTestSupport.stepOne("apply." + domain, email))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("stepToken").asString();
    }

    private void stepTwo(String token) throws Exception {
        mvc.perform(post("/api/public/applications/" + token + "/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Proxy-Secret", ApplyTestSupport.SECRET)
                        .header("X-Client-IP", "10.3.0." + (NEXT_ADDRESS.getAndIncrement() % 200))
                        .content(json.writeValueAsString(ApplyTestSupport.stepTwo())))
                .andExpect(status().isOk());
    }

    private JsonNode read(String url) throws Exception {
        String body = mvc.perform(get(url).with(staff("CUSTOMER:READ")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    @Test
    void eachListHoldsItsOwnStatus() throws Exception {
        String lead = email("sold");
        String abandoned = email("sold");
        String failed = email("error");
        stepTwo(stepOne("recordsone.ca", lead));
        stepOne("recordsone.ca", abandoned);
        stepTwo(stepOne("recordsone.ca", failed));

        JsonNode leads = read("/api/applications?status=LEAD&search=" + lead);
        assertThat(leads.path("totalElements").asInt()).isEqualTo(1);
        JsonNode row = leads.path("content").get(0);
        assertThat(row.path("email").asString()).isEqualTo(lead);
        assertThat(row.path("name").asString()).isEqualTo("Secretname Tester");
        assertThat(row.path("phone").asString()).isEqualTo("(514) 555-1234");
        assertThat(row.path("firstName").asString()).isEqualTo("Secretname");
        assertThat(row.path("province").isNull()).isFalse();
        assertThat(row.path("brand").asString()).isEqualTo("recordsone.ca");
        assertThat(row.path("brandDomain").asString()).isEqualTo("recordsone.ca");
        assertThat(row.path("leadscoutStatus").asString()).isEqualTo("SOLD");
        assertThat(row.path("amount").asInt()).isEqualTo(1500);
        assertThat(row.path("test").asBoolean()).isTrue();

        assertThat(read("/api/applications?status=ABANDONED&search=" + abandoned).path("totalElements").asInt()).isEqualTo(1);
        assertThat(read("/api/applications?status=LEAD&search=" + abandoned).path("totalElements").asInt()).isZero();
        assertThat(read("/api/applications?status=FAILED&search=" + failed).path("totalElements").asInt()).isEqualTo(1);
    }

    @Test
    void theNewestComesFirstAndPagesWork() throws Exception {
        String a = email("sold");
        String b = email("sold");
        stepOne("recordsone.ca", a);
        stepOne("recordsone.ca", b);

        JsonNode page = read("/api/applications?status=ABANDONED&size=1&search=-" + run + "-");
        assertThat(page.path("content").size()).isEqualTo(1);
        assertThat(page.path("totalElements").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(page.path("content").get(0).path("email").asString()).isEqualTo(b);
    }

    @Test
    void aListCanBeSortedByAColumn() throws Exception {
        String first = "aaa" + email("sold");
        String last = "zzz" + email("sold");
        stepOne("recordsone.ca", last);
        stepOne("recordsone.ca", first);

        String all = "/api/applications?status=ABANDONED&size=100&search=-" + run + "-";
        JsonNode up = read(all + "&sort=email,asc").path("content");
        JsonNode down = read(all + "&sort=email,desc").path("content");
        assertThat(up.get(0).path("email").asString()).isEqualTo(first);
        assertThat(down.get(0).path("email").asString()).isEqualTo(last);

        // Name and phone are encrypted, so they cannot be sorted.
        mvc.perform(get(all + "&sort=name,asc").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
    }

    @Test
    void searchTreatsItsTextAsPlainText() throws Exception {
        stepOne("recordsone.ca", email("sold"));
        assertThat(read("/api/applications?status=ABANDONED&search=%25%25%25").path("totalElements").asInt()).isZero();
    }

    @Test
    void theBrandFilterWorks() throws Exception {
        String email = email("sold");
        stepOne("recordstwo.ca", email);
        String two = brands.findByDomain("recordstwo.ca").orElseThrow().getPublicId();
        String one = brands.findByDomain("recordsone.ca").orElseThrow().getPublicId();

        assertThat(read("/api/applications?status=ABANDONED&brand=" + two + "&search=" + email).path("totalElements").asInt()).isEqualTo(1);
        assertThat(read("/api/applications?status=ABANDONED&brand=" + one + "&search=" + email).path("totalElements").asInt()).isZero();
    }

    @Test
    void aClientsPageShowsEveryApplicationWithItsHistory() throws Exception {
        String email = email("flaky");
        stepOne("recordsone.ca", email);
        stepTwo(stepOne("recordstwo.ca", email));

        String clientId = read("/api/applications?status=LEAD&search=" + email).path("content").get(0).path("clientId").asString();
        JsonNode client = read("/api/clients/" + clientId);

        assertThat(client.path("email").asString()).isEqualTo(email);
        JsonNode applications = client.path("applications");
        assertThat(applications.size()).isEqualTo(2);

        JsonNode newest = applications.get(0);
        assertThat(newest.path("status").asString()).isEqualTo("LEAD");
        assertThat(newest.path("brand").asString()).isEqualTo("recordstwo.ca");
        assertThat(newest.path("answers").path("firstName").asString()).isEqualTo("Secretname");
        assertThat(newest.path("answers").path("monthlyIncome").asInt()).isEqualTo(2200);
        assertThat(newest.path("tracking").path("aff_utm_source").asString()).isEqualTo("google");
        assertThat(newest.path("tracking").has("not_allowed")).isFalse();
        assertThat(newest.path("ip").asString()).startsWith("10.");
        assertThat(newest.path("sends").size()).isEqualTo(2);
        assertThat(newest.path("sends").get(0).path("problem").asString()).isNotBlank();
        assertThat(newest.path("sends").get(1).path("leadscoutStatus").asString()).isEqualTo("SOLD");
        assertThat(newest.path("sends").get(1).path("request").asString()).contains("Secretname");

        assertThat(applications.get(1).path("status").asString()).isEqualTo("RETURNED");
    }

    @Test
    void anUnknownClientIsNotFound() throws Exception {
        mvc.perform(get("/api/clients/CL-NOPE-NOPE").with(staff("CUSTOMER:READ"))).andExpect(status().isNotFound());
    }

    @Test
    void theOverviewCountsByDayBrandAndAnswer() throws Exception {
        String brand = brands.findByDomain("recordstwo.ca").orElseThrow().getPublicId();
        JsonNode before = read("/api/applications/overview?days=7&includeTest=true&brand=" + brand);

        stepTwo(stepOne("recordstwo.ca", email("sold")));
        stepTwo(stepOne("recordstwo.ca", email("exists")));
        stepTwo(stepOne("recordstwo.ca", email("error")));
        stepOne("recordstwo.ca", email("sold"));

        JsonNode after = read("/api/applications/overview?days=7&includeTest=true&brand=" + brand);
        assertThat(after.path("leads").asInt() - before.path("leads").asInt()).isEqualTo(2);
        assertThat(after.path("failed").asInt() - before.path("failed").asInt()).isEqualTo(1);
        assertThat(after.path("abandoned").asInt() - before.path("abandoned").asInt()).isEqualTo(1);
        assertThat(after.path("leadscout").path("SOLD").asInt() - before.path("leadscout").path("SOLD").asInt()).isEqualTo(1);
        assertThat(after.path("leadscout").path("EXISTS").asInt() - before.path("leadscout").path("EXISTS").asInt()).isEqualTo(1);
        // Failed people have an answer too, and every answer is listed.
        assertThat(after.path("leadscout").path("ERROR").asInt() - before.path("leadscout").path("ERROR").asInt()).isEqualTo(1);
        assertThat(after.path("leadscout").has("NONE")).isTrue();

        JsonNode daily = after.path("daily");
        assertThat(daily.size()).isEqualTo(7);
        assertThat(daily.get(6).path("leads").asInt()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void theOverviewCountsEachPersonOnceWithTheirBestOutcome() throws Exception {
        String brand = brands.findByDomain("recordstwo.ca").orElseThrow().getPublicId();
        JsonNode before = read("/api/applications/overview?days=7&includeTest=true&brand=" + brand);

        // The same person: stops after step 1, then applies twice in full.
        String person = email("sold");
        stepOne("recordstwo.ca", person);
        stepTwo(stepOne("recordstwo.ca", person));
        stepTwo(stepOne("recordstwo.ca", person));

        JsonNode after = read("/api/applications/overview?days=7&includeTest=true&brand=" + brand);
        assertThat(after.path("leads").asInt() - before.path("leads").asInt()).isEqualTo(1);
        assertThat(after.path("abandoned").asInt() - before.path("abandoned").asInt()).isZero();
        assertThat(after.path("funnel").path("visitors").asInt()).isGreaterThanOrEqualTo(after.path("funnel").path("step1").asInt());
    }

    private static int sum(JsonNode daily, String field) {
        int total = 0;
        for (JsonNode point : daily) total += point.path(field).asInt();
        return total;
    }

    @Test
    void theChartCanShowHoursDaysOrWeeks() throws Exception {
        String brand = brands.findByDomain("recordstwo.ca").orElseThrow().getPublicId();
        stepTwo(stepOne("recordstwo.ca", email("sold")));
        stepOne("recordstwo.ca", email("sold"));
        String base = "/api/applications/overview?days=7&includeTest=true&brand=" + brand;

        // Day stays the default, so nothing breaks.
        JsonNode days = read(base);
        assertThat(days.path("bucket").asString()).isEqualTo("day");
        assertThat(days.path("daily").size()).isEqualTo(7);
        assertThat(days.path("daily").get(0).path("date").asString()).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}");

        // Hours: every hour of every day, empty ones as 0. Same people, cut finer.
        JsonNode hours = read(base + "&bucket=hour");
        assertThat(hours.path("bucket").asString()).isEqualTo("hour");
        assertThat(hours.path("daily").size()).isEqualTo(7 * 24);
        assertThat(hours.path("daily").get(0).path("date").asString()).endsWith("T00");
        assertThat(hours.path("daily").get(23).path("date").asString()).endsWith("T23");
        assertThat(sum(hours.path("daily"), "leads")).isEqualTo(sum(days.path("daily"), "leads"));
        assertThat(sum(hours.path("daily"), "abandoned")).isEqualTo(sum(days.path("daily"), "abandoned"));

        // Weeks: 7-day blocks from the range's first day.
        JsonNode weeks = read(base + "&bucket=week");
        assertThat(weeks.path("daily").size()).isEqualTo(1);
        assertThat(weeks.path("daily").get(0).path("date").asString()).isEqualTo(days.path("daily").get(0).path("date").asString());
        assertThat(weeks.path("daily").get(0).path("leads").asInt()).isPositive();
    }

    @Test
    void longRangesCanBeGroupedByCalendarMonth() throws Exception {
        // 15 Jan to 10 Apr: four months, the first and last cut to the range.
        JsonNode months = read("/api/applications/overview?from=2020-01-15&to=2020-04-10&bucket=month");
        assertThat(months.path("bucket").asString()).isEqualTo("month");
        JsonNode daily = months.path("daily");
        assertThat(daily.size()).isEqualTo(4);
        assertThat(daily.get(0).path("date").asString()).isEqualTo("2020-01");
        assertThat(daily.get(3).path("date").asString()).isEqualTo("2020-04");
        assertThat(daily.get(1).path("leads").asInt()).isZero();

        // This month holds the same people as its days.
        String brand = brands.findByDomain("recordstwo.ca").orElseThrow().getPublicId();
        String person = email("sold");
        stepOne("recordstwo.ca", person);
        stepTwo(stepOne("recordstwo.ca", person));
        String base = "/api/applications/overview?days=7&includeTest=true&brand=" + brand;
        JsonNode days = read(base);
        JsonNode month = read(base + "&bucket=month");
        assertThat(sum(month.path("daily"), "leads")).isEqualTo(sum(days.path("daily"), "leads"));
        assertThat(month.path("daily").size()).isBetween(1, 2);
    }

    @Test
    void weeksStartOnTheRangesFirstDayAndTheLastCanBeShorter() throws Exception {
        JsonNode weeks = read("/api/applications/overview?from=2020-01-01&to=2020-03-30&bucket=week");
        JsonNode daily = weeks.path("daily");
        assertThat(daily.size()).isEqualTo(13);
        assertThat(daily.get(0).path("date").asString()).isEqualTo("2020-01-01");
        assertThat(daily.get(1).path("date").asString()).isEqualTo("2020-01-08");
        assertThat(daily.get(12).path("date").asString()).isEqualTo("2020-03-25");
        assertThat(daily.get(12).path("leads").asInt()).isZero();

        JsonNode oneDay = read("/api/applications/overview?from=2020-01-01&to=2020-01-01&bucket=hour");
        assertThat(oneDay.path("daily").size()).isEqualTo(24);
        assertThat(oneDay.path("daily").get(9).path("date").asString()).isEqualTo("2020-01-01T09");

        mvc.perform(get("/api/applications/overview?days=30&bucket=hour").with(staff("CUSTOMER:READ")))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/applications/overview?days=7&bucket=year").with(staff("CUSTOMER:READ")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void theOverviewTakesYourOwnDates() throws Exception {
        String brand = brands.findByDomain("recordsone.ca").orElseThrow().getPublicId();
        stepTwo(stepOne("recordsone.ca", email("sold")));
        java.time.LocalDate today = java.time.LocalDate.now();

        // Around today: the new lead is in. A day past today is cut back to today.
        JsonNode now = read("/api/applications/overview?includeTest=true&brand=" + brand
                + "&from=" + today.minusDays(2) + "&to=" + today.plusDays(1));
        assertThat(now.path("leads").asInt()).isPositive();

        // A month long ago: nothing, but one line for each of its 31 days.
        JsonNode old = read("/api/applications/overview?includeTest=true&brand=" + brand + "&from=2020-01-01&to=2020-01-31");
        assertThat(old.path("leads").asInt()).isZero();
        assertThat(old.path("days").asInt()).isEqualTo(31);
        assertThat(old.path("daily").size()).isEqualTo(31);
        assertThat(old.path("funnel").path("step1").asInt()).isZero();

        mvc.perform(get("/api/applications/overview?from=2020-02-01&to=2020-01-01").with(staff("CUSTOMER:READ")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void testApplicationsAreLeftOutOfTheOverviewByDefault() throws Exception {
        String brand = brands.findByDomain("recordsone.ca").orElseThrow().getPublicId();
        stepTwo(stepOne("recordsone.ca", email("sold")));

        assertThat(read("/api/applications/overview?brand=" + brand).path("leads").asInt()).isZero();
        assertThat(read("/api/applications/overview?includeTest=true&brand=" + brand).path("leads").asInt()).isPositive();
    }

    @Test
    void aListCanBeCutToTorontoDays() throws Exception {
        String lateOnTheTenth = email("sold");
        String earlyOnTheTwelfth = email("sold");
        // Toronto is UTC-4 in March 2026: 23:30 on the 10th is 03:30Z on the 11th.
        db.update("UPDATE loan_applications SET created_at = '2026-03-11T03:30:00Z' WHERE step_token = ?",
                stepOne("recordsone.ca", lateOnTheTenth));
        db.update("UPDATE loan_applications SET created_at = '2026-03-12T04:30:00Z' WHERE step_token = ?",
                stepOne("recordsone.ca", earlyOnTheTwelfth));
        String list = "/api/applications?status=ABANDONED&size=100&search=-" + run + "-";

        assertThat(emails(read(list + "&from=2026-03-10&to=2026-03-10"))).contains(lateOnTheTenth).doesNotContain(earlyOnTheTwelfth);
        assertThat(emails(read(list + "&from=2026-03-11&to=2026-03-11"))).doesNotContain(lateOnTheTenth, earlyOnTheTwelfth);
        assertThat(emails(read(list + "&from=2026-03-12&to=2026-03-12"))).contains(earlyOnTheTwelfth).doesNotContain(lateOnTheTenth);
        // Open-ended, and no dates at all.
        assertThat(emails(read(list + "&from=2026-03-11"))).contains(earlyOnTheTwelfth).doesNotContain(lateOnTheTenth);
        assertThat(emails(read(list + "&to=2026-03-11"))).contains(lateOnTheTenth).doesNotContain(earlyOnTheTwelfth);
        assertThat(emails(read(list))).contains(lateOnTheTenth, earlyOnTheTwelfth);
    }

    private static java.util.List<String> emails(JsonNode page) {
        java.util.List<String> found = new java.util.ArrayList<>();
        page.path("content").forEach(row -> found.add(row.path("email").asString()));
        return found;
    }

    @Test
    void stepOneSavesTheProvinceAsPlainText() throws Exception {
        String token = stepOne("recordsone.ca", email("sold"));
        assertThat(db.queryForObject("SELECT province FROM loan_applications WHERE step_token = ?", String.class, token))
                .isEqualTo("QC");
    }

    @Test
    void aListCanBeCutToProvincesOrNoProvince() throws Exception {
        String quebec = email("sold");
        String ontario = email("sold");
        String none = email("sold");
        stepOne("recordsone.ca", quebec);
        db.update("UPDATE loan_applications SET province = 'ON' WHERE step_token = ?", stepOne("recordsone.ca", ontario));
        db.update("UPDATE loan_applications SET province = NULL WHERE step_token = ?", stepOne("recordsone.ca", none));
        String list = "/api/applications?status=ABANDONED&size=100&search=-" + run + "-";

        assertThat(emails(read(list + "&province=QC"))).contains(quebec).doesNotContain(ontario, none);
        assertThat(emails(read(list + "&province=on,qc"))).contains(quebec, ontario).doesNotContain(none);
        assertThat(emails(read(list + "&province=NONE"))).contains(none).doesNotContain(quebec, ontario);
        assertThat(emails(read(list + "&province=ON,NONE"))).contains(ontario, none).doesNotContain(quebec);
        assertThat(emails(read(list))).contains(quebec, ontario, none);
        mvc.perform(get(list + "&province=XX").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
    }

    @Test
    void oldRowsGetTheirProvinceFromTheEncryptedAnswers() throws Exception {
        String token = stepOne("recordsone.ca", email("sold"));
        db.update("UPDATE loan_applications SET province = NULL WHERE step_token = ?", token);
        String broken = stepOne("recordsone.ca", email("sold"));
        db.update("UPDATE loan_applications SET province = NULL, answers = 'not-encrypted' WHERE step_token = ?", broken);

        int[] result = backfill.fill();

        assertThat(result[0]).isGreaterThanOrEqualTo(1);
        assertThat(db.queryForObject("SELECT province FROM loan_applications WHERE step_token = ?", String.class, token))
                .isEqualTo("QC");
        // One that can't be read stays "no province", and a second run changes nothing.
        assertThat(db.queryForObject("SELECT province FROM loan_applications WHERE step_token = ?", String.class, broken)).isNull();
        assertThat(backfill.fill()[0]).isZero();
        // Not left behind for the other tests' lists.
        db.update("DELETE FROM form_steps WHERE application_id = (SELECT id FROM loan_applications WHERE step_token = ?)", broken);
        db.update("DELETE FROM loan_applications WHERE step_token = ?", broken);
    }

    @Test
    void badListDatesAreRefused() throws Exception {
        mvc.perform(get("/api/applications?status=LEAD&from=12-03-2026").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/applications?status=LEAD&to=2026-02-30").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/applications?status=LEAD&from=2026-03-12&to=2026-03-10").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
    }

    @Test
    void aBadPeriodOrListIsRefused() throws Exception {
        mvc.perform(get("/api/applications/overview?days=8").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/applications?status=SENDING").with(staff("CUSTOMER:READ"))).andExpect(status().isBadRequest());
    }

    @Test
    void onlyStaffWithThePermissionMayRead() throws Exception {
        for (String url : new String[] {"/api/applications?status=LEAD", "/api/applications/overview",
                "/api/applications/brands", "/api/clients/CL-NOPE-NOPE"}) {
            mvc.perform(get(url)).andExpect(status().isUnauthorized());
            mvc.perform(get(url).with(staff())).andExpect(status().isForbidden());
        }
    }
}
