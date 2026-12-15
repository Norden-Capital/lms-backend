package org.example.backend.service;

import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import org.example.backend.dto.ApplicationDtos;
import org.example.backend.dto.PageResponse;
import org.example.backend.entity.ApplicationEvent;
import org.example.backend.entity.ApplicationStatus;
import org.example.backend.entity.Brand;
import org.example.backend.entity.Client;
import org.example.backend.entity.LoanApplication;
import org.example.backend.exception.ApiException;
import org.example.backend.repository.ApplicationEventRepository;
import org.example.backend.repository.BrandRepository;
import org.example.backend.repository.ClientRepository;
import org.example.backend.repository.LoanApplicationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** What the LMS pages read about clients: the three lists, one client, and the daily numbers. */
@Service
public class ClientRecordsService {

    private static final Logger log = LoggerFactory.getLogger(ClientRecordsService.class);

    private static final Set<ApplicationStatus> LISTS =
            Set.of(ApplicationStatus.LEAD, ApplicationStatus.ABANDONED, ApplicationStatus.FAILED);
    private static final Set<Integer> PERIODS = Set.of(7, 30, 90);
    private static final int MAX_PAGE_SIZE = 100;
    /** Every answer LeadScout can give, and NONE when it gave none (a timeout, say). All are listed, even at 0. */
    private static final List<String> LEADSCOUT_ANSWERS = List.of("SOLD", "CPF", "NOT_SOLD", "EXISTS", "ERROR", "NONE");

    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final LoanApplicationRepository applications;
    private final ApplicationEventRepository events;
    private final ClientRepository clients;
    private final BrandRepository brands;
    private final ChannelService channels;
    private final EncryptionService encryption;
    private final ObjectMapper objectMapper;
    private final ZoneId zone;
    private final UnsubscribeService unsubscribes;

    public ClientRecordsService(LoanApplicationRepository applications,
                                ApplicationEventRepository events,
                                ClientRepository clients,
                                BrandRepository brands,
                                ChannelService channels,
                                EncryptionService encryption,
                                ObjectMapper objectMapper,
                                @Value("${app.seo.timezone:America/Toronto}") String timezone,
                                UnsubscribeService unsubscribes) {
        this.unsubscribes = unsubscribes;
        this.applications = applications;
        this.events = events;
        this.clients = clients;
        this.brands = brands;
        this.channels = channels;
        this.encryption = encryption;
        this.objectMapper = objectMapper;
        this.zone = ZoneId.of(timezone);
    }

    /**
     * The columns a list can be sorted by, and what each one sorts. The answers
     * (name, phone, birth date, province, income, employer) are not here: they are
     * encrypted, so the database cannot order them.
     */
    private static final Map<String, String> SORTABLE = Map.of(
            "id", "publicId",
            "email", "client.email",
            "brand", "brand.name",
            "channel", "channel",
            "amount", "requestedAmount",
            "result", "leadscoutStatus",
            "createdAt", "createdAt");

    /**
     * One page of a list, newest first unless {@code sort} says otherwise. The
     * answers are encrypted, so {@code search} can only look at the email and the
     * application's id.
     *
     * @param sort {@code field,direction}, a field from {@link #SORTABLE}
     * @param start the first day (yyyy-MM-dd, Toronto), or null for no start. Added 2026-12-15.
     * @param end   the last day, included, or null for no end
     * @param province codes such as "ON,QC", and NONE for no province; null for all. Added 2026-12-15.
     */
    @Transactional(readOnly = true)
    public PageResponse<ApplicationDtos.Row> list(ApplicationStatus status, String brand, String channel,
                                                  String search, int page, int size, String sort,
                                                  String start, String end, String province) {
        if (!LISTS.contains(status)) throw ApiException.badRequest("There is no such list.");
        Set<String> provinces = new HashSet<>();
        boolean noProvince = false;
        if (province != null && !province.isBlank()) {
            for (String part : province.split(",")) {
                String code = part.trim().toUpperCase(Locale.ROOT);
                if (code.isEmpty()) continue;
                if (Provinces.NONE.equals(code)) noProvince = true;
                else if (Provinces.CODES.contains(code)) provinces.add(code);
                else throw ApiException.badRequest("Choose a province like ON, or NONE.");
            }
        }
        boolean withoutProvince = noProvince;
        LocalDate first = day(start);
        LocalDate last = day(end);
        if (first != null && last != null && last.isBefore(first)) {
            throw ApiException.badRequest("The end comes before the start.");
        }
        // Same day rule as the overview: from the first day's midnight to the day after the last, Toronto time.
        Instant since = first == null ? null : first.atStartOfDay(zone).toInstant();
        Instant until = last == null ? null : last.plusDays(1).atStartOfDay(zone).toInstant();

        Specification<LoanApplication> filter = (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            where.add(cb.equal(root.get("status"), status));
            if (brand != null && !brand.isBlank()) {
                where.add(cb.equal(root.join("brand", JoinType.INNER).get("publicId"), brand));
            }
            if (channel != null && !channel.isBlank()) {
                where.add(cb.equal(root.get("channel"), channel));
            }
            if (search != null && !search.isBlank()) {
                String like = "%" + search.trim().toLowerCase(Locale.ROOT)
                        .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                where.add(cb.or(
                        cb.like(cb.lower(root.join("client", JoinType.INNER).get("email")), like, '\\'),
                        cb.like(cb.lower(root.get("publicId")), like, '\\')));
            }
            if (since != null) where.add(cb.greaterThanOrEqualTo(root.get("createdAt"), since));
            if (until != null) where.add(cb.lessThan(root.get("createdAt"), until));
            if (!provinces.isEmpty() || withoutProvince) {
                List<Predicate> any = new ArrayList<>();
                if (!provinces.isEmpty()) any.add(root.get("province").in(provinces));
                if (withoutProvince) any.add(cb.isNull(root.get("province")));
                where.add(cb.or(any.toArray(Predicate[]::new)));
            }
            return cb.and(where.toArray(Predicate[]::new));
        };

        PageRequest request = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE), sortOf(sort));
        Page<LoanApplication> found = applications.findAll(filter, request);
        return PageResponse.from(found.map(this::row));
    }

    /** A day from the lists' {@code from} or {@code to}; null when not given. */
    private static LocalDate day(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return LocalDate.parse(text.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw ApiException.badRequest("Dates look like 2026-11-10.");
        }
    }

    /** {@code field,direction} into a {@link Sort}; the newest first breaks ties, so pages never shuffle. */
    /** One answer as text, or null when it was not given (step 2 of an abandoned form, say). */
    private static String answer(Map<String, Object> data, String key) {
        Object value = data.get(key);
        return value == null || text(value).isBlank() ? null : text(value);
    }

    private static Sort sortOf(String sort) {
        Sort newest = Sort.by(Sort.Direction.DESC, "createdAt", "id");
        if (sort == null || sort.isBlank()) return newest;
        String[] parts = sort.split(",");
        String property = SORTABLE.get(parts[0].trim());
        if (property == null) {
            throw ApiException.badRequest("Cannot sort by " + parts[0].trim() + ". Allowed: "
                    + String.join(", ", new java.util.TreeSet<>(SORTABLE.keySet())) + ".");
        }
        Sort.Direction direction = parts.length > 1 && parts[1].trim().equalsIgnoreCase("desc")
                ? Sort.Direction.DESC : Sort.Direction.ASC;
        return Sort.by(direction, property).and(newest);
    }

    private ApplicationDtos.Row row(LoanApplication application) {
        Map<String, Object> data = asObject(read(application).get("data"));
        String name = (text(data.get("firstName")) + " " + text(data.get("lastName"))).trim();
        return new ApplicationDtos.Row(
                application.getPublicId(),
                application.getClient().getPublicId(),
                application.getClient().getEmail(),
                name.isEmpty() ? null : name,
                answer(data, "firstName"),
                answer(data, "lastName"),
                answer(data, "phone"),
                answer(data, "birthDate"),
                answer(data, "province"),
                answer(data, "incomeType"),
                answer(data, "employerName"),
                application.getBrand().getName(),
                application.getBrand().getLogoUrl(),
                application.getBrand().getDomain(),
                application.getStatus().name(),
                application.getLeadscoutStatus(),
                application.getRequestedAmount(),
                application.getLanguage(),
                isTest(application),
                application.getChannel(),
                application.getCreatedAt(),
                application.getUpdatedAt());
    }

    /** The channels seen so far and the ones with a link, for the list's filter. */
    @Transactional(readOnly = true)
    public List<String> channelOptions() {
        java.util.TreeSet<String> names = new java.util.TreeSet<>(channels.list());
        names.add(ChannelService.SEO);
        names.addAll(applications.channels());
        return List.copyOf(names);
    }

    /** A client, with every time they applied. */
    @Transactional(readOnly = true)
    public ApplicationDtos.ClientDetail client(String id) {
        Client client = clients.findByPublicId(id == null ? "" : id)
                .orElseThrow(() -> ApiException.notFound("Client not found."));

        List<ApplicationDtos.ApplicationDetail> details = new ArrayList<>();
        for (LoanApplication application : applications.findByClientOrderByCreatedAtDescIdDesc(client)) {
            Map<String, Object> stored = read(application);
            List<ApplicationDtos.Send> sends = events.findByApplicationOrderByCreatedAtAscIdAsc(application).stream()
                    .map(this::send)
                    .toList();
            details.add(new ApplicationDtos.ApplicationDetail(
                    application.getPublicId(),
                    application.getBrand().getName(),
                    application.getBrand().getLogoUrl(),
                    application.getBrand().getDomain(),
                    application.getChannel(),
                    application.getStatus().name(),
                    application.getLeadscoutStatus(),
                    application.getRedirectUrl(),
                    application.getRequestedAmount(),
                    application.getLanguage(),
                    isTest(application),
                    application.getConsentAt(),
                    application.getCreatedAt(),
                    application.getUpdatedAt(),
                    stored.get("ip") == null ? null : text(stored.get("ip")),
                    stored.get("userAgent") == null ? null : text(stored.get("userAgent")),
                    asObject(stored.get("data")),
                    asObject(stored.get("extra")),
                    sends));
        }
        return new ApplicationDtos.ClientDetail(client.getPublicId(), client.getEmail(), client.getCreatedAt(), details,
                unsubscribes.forEmail(client.getEmail()));
    }

    private ApplicationDtos.Send send(ApplicationEvent event) {
        return new ApplicationDtos.Send(event.getCreatedAt(), event.getMode(), event.getHttpStatus(),
                event.getLeadscoutStatus(), event.getProblem(), event.getDurationMs(),
                decryptOrNull(event.getRequest()), decryptOrNull(event.getResponse()));
    }

    /** The brands, for the filter: anybody who can see the lists, unlike the Owner-only Brands page. */
    @Transactional(readOnly = true)
    public List<ApplicationDtos.BrandOption> brandOptions() {
        return brands.findAllByOrderByNameAscEmailAsc().stream()
                .map(brand -> new ApplicationDtos.BrandOption(brand.getPublicId(), brand.getName(), brand.getDomain(), brand.getLogoUrl()))
                .toList();
    }

    /** The numbers for Leads Overview: the last {@code days} days, on the business calendar. */
    @Transactional(readOnly = true)
    public ApplicationDtos.Overview overview(int days, String brand, boolean includeTest) {
        return overview(days, brand, includeTest, null, null);
    }

    /**
     * The last {@code days} days, or the owner's own dates when {@code start} and
     * {@code end} are given (yyyy-MM-dd, both days counted) — added 2026-11-10.
     */
    public ApplicationDtos.Overview overview(int days, String brand, boolean includeTest, String start, String end) {
        return overview(days, brand, includeTest, start, end, ChannelService.PEOPLE);
    }

    public ApplicationDtos.Overview overview(int days, String brand, boolean includeTest, String start, String end,
                                             String view) {
        return overview(days, brand, includeTest, start, end, view, DAY);
    }

    public static final String HOUR = "hour";
    public static final String DAY = "day";
    public static final String WEEK = "week";
    public static final String MONTH = "month";

    /** {@code view} picks the funnel's numbers: "people" (each person once) or "tries" (every time) — 2026-11-17. */
    @Transactional(readOnly = true)
    public ApplicationDtos.Overview overview(int days, String brand, boolean includeTest, String start, String end,
                                             String view, String bucket) {
        String size = bucket == null || bucket.isBlank() ? DAY : bucket.trim().toLowerCase(Locale.ROOT);
        if (!HOUR.equals(size) && !DAY.equals(size) && !WEEK.equals(size) && !MONTH.equals(size)) {
            throw ApiException.badRequest("bucket is hour, day, week or month.");
        }
        String funnelView = view == null || view.isBlank() ? ChannelService.PEOPLE : view.trim().toLowerCase(Locale.ROOT);
        if (!ChannelService.PEOPLE.equals(funnelView) && !ChannelService.TRIES.equals(funnelView)) {
            throw ApiException.badRequest("view is people or tries.");
        }
        LocalDate today = LocalDate.now(zone);
        LocalDate first;
        LocalDate last;
        if (start != null && !start.isBlank() && end != null && !end.isBlank()) {
            try {
                first = LocalDate.parse(start);
                last = LocalDate.parse(end);
            } catch (java.time.format.DateTimeParseException e) {
                throw ApiException.badRequest("Dates look like 2026-11-10.");
            }
            if (last.isBefore(first)) throw ApiException.badRequest("The end comes before the start.");
            if (last.isAfter(today)) last = today;
            if (first.isAfter(last)) throw ApiException.badRequest("Pick dates up to today.");
            if (first.plusDays(366).isBefore(last)) throw ApiException.badRequest("Pick a year or less.");
            days = (int) java.time.temporal.ChronoUnit.DAYS.between(first, last) + 1;
        } else {
            if (!PERIODS.contains(days)) throw ApiException.badRequest("Choose 7, 30 or 90 days.");
            last = today;
            first = today.minusDays(days - 1L);
        }
        Instant from = first.atStartOfDay(zone).toInstant();
        Instant until = last.plusDays(1).atStartOfDay(zone).toInstant();
        List<String> modes = includeTest ? List.of("live", "test", "fake") : List.of("live");
        if (HOUR.equals(size) && days > 7) throw ApiException.badRequest("Hours are for 7 days or less.");

        // The chart's points (2026-11-19): every hour, day or 7-day block of the
        // range, empty ones as 0. Weeks start on the range's first day.
        Map<String, int[]> perDay = new LinkedHashMap<>();
        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
            if (HOUR.equals(size)) {
                for (int hour = 0; hour < 24; hour++) perDay.put(hourKey(day, hour), new int[3]);
            } else {
                perDay.putIfAbsent(bucketOf(day.toString() + "T00", size, first), new int[3]);
            }
        }
        Map<String, Integer> bestInBucket = new LinkedHashMap<>();
        Map<Long, int[]> perBrand = new LinkedHashMap<>();
        Map<String, Integer> leadscout = new LinkedHashMap<>();
        LEADSCOUT_ANSWERS.forEach(answer -> leadscout.put(answer, 0));

        List<Brand> allBrands = brands.findAllByOrderByNameAscEmailAsc();
        allBrands.forEach(item -> perBrand.put(item.getId(), new int[3]));
        Long onlyBrand = brand == null || brand.isBlank() ? null : allBrands.stream()
                .filter(item -> item.getPublicId().equals(brand))
                .map(Brand::getId)
                .findFirst()
                .orElseThrow(() -> ApiException.badRequest("There is no such brand."));

        // People, not applications (2026-11-09), so the cards, chart, tables and
        // funnel agree: each person counts once a day in the chart, and once in the
        // period's cards and brand table, with their best outcome (lead, then
        // failed, then abandoned). A lead's LeadScout answer is its latest.
        Map<Long, Object[]> bestOfPerson = new LinkedHashMap<>();
        Map<String, Object[]> bestOfPersonAndBrand = new LinkedHashMap<>();
        Map<String, Object[]> bestOfPersonAndChannel = new LinkedHashMap<>();
        for (Object[] line : applications.dailyCounts(from, until, zone.getId(), modes)) {
            String date = bucketOf((String) line[0], size, first);
            Long brandId = ((Number) line[1]).longValue();
            Long clientId = ((Number) line[2]).longValue();
            int column = columnOf((String) line[3]);
            if (column < 0) continue;
            Object[] outcome = {column, line[4]};

            // Since 2026-11-19 a picked brand counts in the brand table alone, too.
            if (onlyBrand != null && !onlyBrand.equals(brandId)) continue;
            bestOfPersonAndBrand.merge(brandId + ":" + clientId, new Object[] {column, brandId}, ClientRecordsService::better);
            String channel = (String) line[5];
            bestOfPersonAndChannel.merge(channel + "|" + clientId, new Object[] {column, channel}, ClientRecordsService::better);
            // Each person once per brand and point, with their best outcome there.
            bestInBucket.merge(date + "|" + brandId + ":" + clientId, column,
                    (old, next) -> rank(next) <= rank(old) ? next : old);
            // Later days come later for a person, so a tie keeps the latest answer.
            bestOfPerson.merge(clientId, outcome, ClientRecordsService::better);
        }

        bestInBucket.forEach((key, column) -> {
            int[] point = perDay.get(key.substring(0, key.indexOf('|')));
            if (point != null) point[column]++;
        });

        int[] totals = new int[3];
        bestOfPerson.values().forEach(outcome -> {
            int column = (int) outcome[0];
            totals[column]++;
            // Everyone sent to LeadScout — leads and failed — has an answer; abandoned people were never sent.
            if (column != 1) {
                String answer = outcome[1] == null || ((String) outcome[1]).isBlank() ? "NONE" : (String) outcome[1];
                leadscout.merge(leadscout.containsKey(answer) ? answer : "NONE", 1, Integer::sum);
            }
        });
        bestOfPersonAndBrand.values().forEach(outcome -> perBrand.get((Long) outcome[1])[(int) outcome[0]]++);
        Map<String, int[]> perChannel = new LinkedHashMap<>();
        bestOfPersonAndChannel.values().forEach(outcome ->
                perChannel.computeIfAbsent((String) outcome[1], k -> new int[3])[(int) outcome[0]]++);

        List<ApplicationDtos.Day> daily = perDay.entrySet().stream()
                .map(e -> new ApplicationDtos.Day(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]))
                .toList();
        // Brand rows get the funnel's columns too (2026-11-19). A picked brand is its only row.
        Map<Long, int[]> stepsPerBrand = channels.perBrand(first, last, from, until, modes, onlyBrand, funnelView);
        List<ApplicationDtos.BrandCount> byBrand = allBrands.stream()
                .filter(item -> onlyBrand == null || onlyBrand.equals(item.getId()))
                .map(item -> {
                    int[] count = perBrand.get(item.getId());
                    int[] steps = stepsPerBrand.getOrDefault(item.getId(), new int[4]);
                    return new ApplicationDtos.BrandCount(item.getPublicId(), item.getName(),
                            steps[0], steps[1], steps[2], steps[3], count[0], count[1], count[2]);
                })
                .sorted(Comparator.comparingInt(ApplicationDtos.BrandCount::leads).reversed())
                .toList();

        // Channel lines get leads, abandoned and failed: each person once per channel, best result.
        ApplicationDtos.Funnel funnel = channels.funnel(first, last, from, until, modes, onlyBrand, funnelView);
        List<ApplicationDtos.ChannelCount> lines = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (ApplicationDtos.ChannelCount line : funnel.channels()) {
            int[] result = perChannel.getOrDefault(line.channel(), new int[3]);
            seen.add(line.channel());
            lines.add(new ApplicationDtos.ChannelCount(line.channel(), line.visitors(), line.step1(), line.step2(), line.step3(),
                    result[0], result[1], result[2]));
        }
        perChannel.forEach((channel, result) -> {
            if (!seen.contains(channel)) lines.add(new ApplicationDtos.ChannelCount(channel, 0, 0, 0, 0, result[0], result[1], result[2]));
        });
        funnel = new ApplicationDtos.Funnel(funnel.visitors(), funnel.step1(), funnel.step2(), funnel.step3(), lines,
                funnel.view(), funnel.exactFrom());
        return new ApplicationDtos.Overview(days, includeTest, totals[0], totals[1], totals[2], leadscout, size, daily, byBrand,
                funnel);
    }

    private static String hourKey(LocalDate day, int hour) {
        return day + (hour < 10 ? "T0" : "T") + hour;
    }

    /**
     * "2026-11-19T14" → its chart point: the hour itself, its day, its 7-day
     * block's first day, or its calendar month ("2026-11", added 2026-11-19).
     */
    private static String bucketOf(String hour, String size, LocalDate first) {
        if (HOUR.equals(size)) return hour;
        if (MONTH.equals(size)) return hour.substring(0, 7);
        LocalDate day = LocalDate.parse(hour.substring(0, 10));
        if (DAY.equals(size)) return day.toString();
        long block = java.time.temporal.ChronoUnit.DAYS.between(first, day) / 7;
        return first.plusDays(block * 7).toString();
    }

    /** The better of two outcomes {column, ...}: lead, then failed, then abandoned. A tie keeps the newer one. */
    private static Object[] better(Object[] old, Object[] next) {
        return rank((int) next[0]) <= rank((int) old[0]) ? next : old;
    }

    private static int rank(int column) {
        return switch (column) {
            case 0 -> 0;
            case 2 -> 1;
            default -> 2;
        };
    }

    /** Leads, abandoned, failed. The rest are on their way or history, and are not counted. */
    private static int columnOf(String status) {
        return switch (status) {
            case "LEAD" -> 0;
            case "ABANDONED" -> 1;
            case "FAILED" -> 2;
            default -> -1;
        };
    }

    private static boolean isTest(LoanApplication application) {
        return !LeadScoutClient.LIVE.equals(application.getMode());
    }

    /** One unreadable application (a changed key, say) must not take the whole list down. */
    private Map<String, Object> read(LoanApplication application) {
        try {
            return objectMapper.readValue(encryption.decrypt(application.getAnswers()), JSON_OBJECT);
        } catch (RuntimeException e) {
            log.error("Could not read the answers of {}: {}", application.getPublicId(), e.getMessage());
            return Map.of();
        }
    }

    private String decryptOrNull(String value) {
        try {
            return encryption.decrypt(value);
        } catch (RuntimeException e) {
            log.error("Could not read a LeadScout record: {}", e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : Map.of();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
