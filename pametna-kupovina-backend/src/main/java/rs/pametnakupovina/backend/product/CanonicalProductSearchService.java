package rs.pametnakupovina.backend.product;

import org.springframework.stereotype.Service;
import rs.pametnakupovina.backend.FieldRefusal;
import rs.pametnakupovina.backend.matching.EanValidator;
import rs.pametnakupovina.backend.matching.ParsedQuantity;
import rs.pametnakupovina.backend.matching.ProductMatchScorer;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;
import rs.pametnakupovina.backend.matching.ProductQuantityParser;
import rs.pametnakupovina.backend.matching.SearchSpellingCorrector;
import rs.pametnakupovina.backend.privacy.PreciseLocation;
import rs.pametnakupovina.backend.shoppinglist.ShoppingIntentResolver;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class CanonicalProductSearchService {

    private static final int MAX_QUERY_LENGTH = 500;
    private static final int MAX_LIMIT = 100;
    private static final int MIN_SEARCH_LETTERS = 2;
    private static final BigDecimal EXACT_EAN_SCORE =
            new BigDecimal("1.0000");
    private static final int FAR_AWAY = 4;
    // "piletina oko 1kg" still names only chicken: "oko" and "cca" belong
    // to the amount, not to the thing.
    private static final Pattern PACKAGE_WORD =
            Pattern.compile("(?<= )([0-9]+|l|ml|lit|g|gr|kg|kom|komad|komada|x|oko|cca|otprilike)(?= )");
    // Food for a cat or a dog, a pizza or a ready meal share the words of
    // what a shop sells fresh ("Whiskas sa piletinom", "pica sa piletinom").
    // They come after the rest unless the query asks for them.
    private static final Pattern ANOTHER_AISLE_WORD = Pattern.compile(
            "\\b(whiskas|felix|friskies|kitekat|sheba|pedigree|purina|chappi|dreamies|macke|macka|mace"
                    + "|macje|maca|pse|psa|pas|pasa|psi|ljubim[a-z]*|cat|dog|pica|pizza|pizze"
                    // A ready meal or a cold cut made of it ("Carnex meksičko
                    // jelo sa piletinom", the shortened "jelosa", "Meso rol piletina") is not
                    // the meat.
                    + "|jel[ao][a-z]*|obrok|gotov[a-z]*|mac|sendvic[a-z]*|burger[a-z]*|tortilj[a-z]*|wrap"
                    + "|pastet[a-z]*|rol|narez[a-z]*|salam[a-z]*|virsl[a-z]*|parizer|hrenovk[a-z]*"
                    + "|kobasic[a-z]*|supa|supe|corba|kroket[a-z]*|nuget[a-z]*|nuggets)\\b");

    private final CanonicalProductSearchRepository searchRepository;
    private final ProductNameNormalizer productNameNormalizer;
    private final ProductQuantityParser productQuantityParser;
    private final ProductMatchScorer productMatchScorer;
    private final EanValidator eanValidator;
    private final ShoppingIntentResolver shoppingIntentResolver;
    private final SearchSpellingCorrector searchSpellingCorrector;
    private final CatalogMemo memo;
    // Twenty new searches at once shared two cores and all finished near the
    // end (median 1,06 s, the slowest 1,28 s; proba 5.11.2026). Taken in turn,
    // as many at once as there are cores, half are done in half the time.
    private final Semaphore databaseTurns =
            new Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors()), true);

    public CanonicalProductSearchService(
            CanonicalProductSearchRepository searchRepository,
            ProductNameNormalizer productNameNormalizer,
            ProductQuantityParser productQuantityParser,
            ProductMatchScorer productMatchScorer,
            EanValidator eanValidator,
            ShoppingIntentResolver shoppingIntentResolver,
            SearchSpellingCorrector searchSpellingCorrector,
            CatalogMemo memo
    ) {
        this.searchRepository = searchRepository;
        this.productNameNormalizer = productNameNormalizer;
        this.productQuantityParser = productQuantityParser;
        this.productMatchScorer = productMatchScorer;
        this.eanValidator = eanValidator;
        this.shoppingIntentResolver = shoppingIntentResolver;
        this.searchSpellingCorrector = searchSpellingCorrector;
        this.memo = memo;
    }

    public CanonicalProductSearchPage search(
            String query,
            int page,
            int limit
    ) {
        return search(query,page,limit,true);
    }

    public CanonicalProductSearchPage search(String query, int page, int limit, boolean includeWithoutPrice) {
        return search(query, page, limit, includeWithoutPrice, null);
    }

    public CanonicalProductSearchPage search(
            String query,
            int page,
            int limit,
            boolean includeWithoutPrice,
            PreciseLocation near
    ) {
        return search(query, page, limit, includeWithoutPrice, near, false);
    }

    /**
     * @param near   gde je kupac; null = redosled bez blizine
     * @param onSale samo proizvodi koje neki lanac danas prodaje na akciji
     */
    public CanonicalProductSearchPage search(
            String query,
            int page,
            int limit,
            boolean includeWithoutPrice,
            PreciseLocation near,
            boolean onSale
    ) {
        validate(query, page, limit);
        requireSearchableLength(query);

        String strippedQuery = query.strip();
        // The same words, page and rounded place are the same answer for
        // everyone, so the first person pays and the rest are answered from
        // memory (šesti test: every phone paid its own first search). An
        // exact place is answered and forgotten.
        if (near != null && !near.isRough()) {
            return answer(strippedQuery, query, page, limit, includeWithoutPrice, near, onSale);
        }
        return memo.rememberShared(
                List.of(CatalogMemo.SEARCH_ANSWER, strippedQuery, page, limit, includeWithoutPrice, onSale,
                        near == null ? "" : near.latitude(), near == null ? "" : near.longitude()),
                () -> answer(strippedQuery, query, page, limit, includeWithoutPrice, near, onSale));
    }

    private CanonicalProductSearchPage answer(
            String strippedQuery,
            String query,
            int page,
            int limit,
            boolean includeWithoutPrice,
            PreciseLocation near,
            boolean onSale
    ) {
        RankedQuery ranked = rank(query, includeWithoutPrice, near);
        List<ScoredRow> scoredRows = ranked.rows();
        if (onSale) {
            var familiesOnSale = searchRepository.findFamiliesOnSale(
                    scoredRows.stream().map(row -> row.source().productFamilyId()).toList());
            scoredRows = scoredRows.stream()
                    .filter(row -> familiesOnSale.contains(row.source().productFamilyId()))
                    .toList();
        }

        int totalElements = scoredRows.size();
        long offset = (long) page * limit;
        int fromIndex = (int) Math.min(offset, totalElements);
        int toIndex = (int) Math.min(offset + limit, totalElements);

        List<ScoredRow> pageRows = scoredRows.subList(fromIndex, toIndex);
        var knownRetailers = searchRepository.findKnownRetailers(pageRows.stream()
                .map(row -> row.source().productFamilyId()).toList());
        // Each chain with how far its nearest shop is: the same five-minute
        // answer the order above read, so no second look at the map.
        Map<Long, Double> chainMeters = ranked.chainMeters();
        Map<Long, List<ProductRetailerAvailability>> availabilityByFamily =
                searchRepository.findAvailability(
                                pageRows.stream()
                                        .map(row -> row.source()
                                                .productFamilyId())
                                        .toList()
                        ).stream()
                        .collect(Collectors.groupingBy(
                                CanonicalProductSearchRepository
                                        .ProductAvailabilityRow
                                        ::productFamilyId,
                                Collectors.mapping(
                                        row -> near == null
                                                ? row.availability()
                                                : row.availability().near(chainMeters.get(row.retailerId())),
                                        Collectors.toList()
                                )
                        ));

        // Da kupac pre izbora vidi da li se proizvod prodaje u blizini: već
        // izračunato za redosled, pa se baza ne pita dvaput.
        Map<Long, Double> nearestMeters = ranked.nearestMeters();

        List<CanonicalProductSearchItem> items = pageRows.stream()
                .map(row -> toItem(
                        row,
                        availabilityByFamily.getOrDefault(
                                row.source().productFamilyId(),
                                List.of()
                        ),
                        knownRetailers.getOrDefault(row.source().productFamilyId(),List.of()),
                        nearestMeters.get(row.source().productFamilyId())
                ))
                .toList();

        int totalPages = totalElements == 0
                ? 0
                : (int) (
                        ((long) totalElements + limit - 1) / limit
                );

        return new CanonicalProductSearchPage(
                strippedQuery,
                ranked.correctedQuery(),
                page,
                limit,
                totalElements,
                totalPages,
                (long) page + 1 < totalPages,
                items,
                near != null
        );
    }

    /**
     * Looks the words up so the next search for them is answered from
     * memory ({@link SearchWarmup}). Nothing is returned or shown.
     */
    void warm(String query) {
        if (query == null || query.isBlank()) {
            return;
        }
        rank(query, true, null);
    }

    // The shopping list's product check picks from these same ranked
    // products, so an item can match anything a shopper can find here.
    public List<ProductSearchCandidate> candidates(String query, int limit) {
        validate(query, 0, limit);

        return rank(query, true, null).rows().stream()
                .limit(limit)
                .map(ScoredRow::source)
                .map(row -> new ProductSearchCandidate(
                        row.productFamilyId(),
                        row.canonicalProductId(),
                        row.name(),
                        row.brand(),
                        row.barcode(),
                        row.quantityValue(),
                        row.baseUnit(),
                        row.nameSimilarity(),
                        row.packageCount()
                ))
                .toList();
    }

    private RankedQuery rank(String query, boolean includeWithoutPrice, PreciseLocation near) {
        String normalizedQuery = productNameNormalizer.normalize(query);

        if (normalizedQuery.isBlank()) {
            throw new IllegalArgumentException(
                    "Parametar query mora sadržati slovo ili broj"
            );
        }

        String validEan = eanValidator.normalize(query.strip())
                .orElse(null);

        // "1,5l kisele vode x2" from a list is looked up as "kisela voda",
        // the way the Cene screen is asked: votka and sona kiselina matched
        // the amount and the form of the words (izveštaj 20.10.2026).
        if (validEan == null) {
            String thing = withoutAmount(normalizedQuery);
            String amount = amountOf(normalizedQuery, thing);
            String dictionary = dictionaryForm(thing);
            if (!dictionary.equals(thing)) {
                // The size still counts: "mleko 1l" before a 200 ml cup.
                normalizedQuery = amount.isEmpty() ? dictionary : dictionary + " " + amount;
            }
        }

        List<CanonicalProductSearchRow> rows = findRows(
                normalizedQuery,
                validEan,
                includeWithoutPrice
        );

        String correctedQuery = null;

        // Nothing at all: the query is no use as typed, so one round of
        // spelling correction can only help. A barcode is either right or
        // wrong and is never guessed at.
        if (rows.isEmpty() && validEan == null) {
            for (String corrected
                    : searchSpellingCorrector.corrections(normalizedQuery)) {
                List<CanonicalProductSearchRow> correctedRows = findRows(
                        corrected,
                        null,
                        includeWithoutPrice
                );

                // A correction that finds nothing either is not worth
                // putting in front of a shopper.
                if (!correctedRows.isEmpty()) {
                    correctedQuery = corrected;
                    normalizedQuery = corrected;
                    rows = correctedRows;
                    break;
                }
            }
        }

        Optional<ParsedQuantity> queryQuantity =
                productQuantityParser.parse(query);

        Optional<ShoppingIntentResolver.ResolvedShoppingIntent> kind =
                bareKind(normalizedQuery);
        Map<Long, Integer> typePriorities = kind
                .map(intent -> searchRepository.findProductTypePriorities(
                        intent.shoppingIntentId()
                ))
                .orElse(Map.of());
        if (kind.isPresent()) {
            rows = withKindFamilies(rows, normalizedQuery, kind.get(), includeWithoutPrice);
        }
        Map<Long, Double> chains = near == null || rows.isEmpty() ? Map.of() : chainMeters(near);
        Map<Long, Double> nearestMeters = nearestMeters(rows, chains);
        Map<Long, Integer> nearness = near == null && kind.isPresent()
                ? spread(rows)
                : bands(nearestMeters);
        Map<Long, Integer> anotherAisle = anotherAisle(rows, normalizedQuery);
        String rankedQuery = normalizedQuery;
        List<Pattern> queryWords = wordStems(withoutAmount(normalizedQuery));
        Map<CanonicalProductSearchRow, Integer> missing = new java.util.IdentityHashMap<>();
        rows.forEach(row -> missing.put(row, missingWords(queryWords, row)));

        List<ScoredRow> scoredRows = rows.stream()
                .map(row -> score(
                        rankedQuery,
                        queryQuantity,
                        row
                ))
                .sorted(
                        Comparator.<ScoredRow, Boolean>comparing(row -> row.source().exactEanMatch(), Comparator.reverseOrder())
                                .thenComparing(row -> row.source().hasUsablePrice(), Comparator.reverseOrder())
                                // A name with every word of the query, in any
                                // form, before one sharing letters with it:
                                // "mleveno meso" before „Mleveni keks“.
                                .thenComparing(row -> missing.getOrDefault(row.source(), 0))
                                // Proizvod koji prodaju samo lanci bez radnje
                                // u krugu od 20 km ide iza svih ostalih, ma
                                // kog tipa bio: kupac u Beogradu ne može da
                                // ga kupi (Cale, 03.12.2026). I dalje se vidi.
                                .thenComparing(row -> farOnly(
                                        nearestMeters,
                                        row.source().productFamilyId()
                                ))
                                .thenComparing(row -> typeRank(
                                        typePriorities,
                                        row.source()
                                ))
                                .thenComparing(row -> anotherAisle.getOrDefault(
                                        row.source().productFamilyId(),
                                        0
                                ))
                                // Ono što je traženo ostaje ispred, a među
                                // tim prvo proizvodi iz lanaca u blizini.
                                .thenComparing(row -> nearness.getOrDefault(
                                        row.source().productFamilyId(),
                                        FAR_AWAY
                                ))
                                .thenComparing(
                                        ScoredRow::score,
                                        Comparator.reverseOrder()
                                )
                                .thenComparing(
                                        row -> row.source()
                                                .nameSimilarity(),
                                        Comparator.reverseOrder()
                                )
                                .thenComparing(row -> row.source().name())
                                .thenComparing(row -> row.source()
                                        .productFamilyId())
                )
                .toList();

        return new RankedQuery(correctedQuery, scoredRows, nearestMeters, chains);
    }

    /** Words that say how much, not what: "1 5 l", "x 2", "pola kg", "oko". */
    private static final java.util.Set<String> AMOUNT_WORDS = java.util.Set.of(
            "g", "gr", "grama", "kg", "kila", "kilo", "kile", "l", "lit", "litar", "litra",
            "ml", "kom", "komad", "komada", "x", "pola", "oko", "cca", "otprilike"
    );

    private static final java.util.Set<String> JOINING_WORDS = java.util.Set.of(
            "za", "sa", "od", "i", "u", "na", "po"
    );

    static String withoutAmount(String normalizedQuery) {
        String[] words = normalizedQuery.split(" ");
        List<String> kept = new java.util.ArrayList<>();
        for (int index = 0; index < words.length; index++) {
            String word = words[index];
            boolean number = word.chars().allMatch(Character::isDigit);
            boolean nextIsAmount = index + 1 < words.length
                    && (AMOUNT_WORDS.contains(words[index + 1])
                    || (words[index + 1].chars().allMatch(Character::isDigit)
                    && index + 2 < words.length && AMOUNT_WORDS.contains(words[index + 2])));
            boolean afterX = index > 0 && words[index - 1].equals("x");
            if (AMOUNT_WORDS.contains(word) || (number && (nextIsAmount || afterX))) {
                continue;
            }
            kept.add(word);
        }
        String cleaned = String.join(" ", kept).trim();
        return cleaned.chars().anyMatch(Character::isLetter) ? cleaned : normalizedQuery;
    }

    /** The words the amount took: "1 l" of "katalog imlek mleko 1 l". */
    private static String amountOf(String normalizedQuery, String thing) {
        if (thing.equals(normalizedQuery)) {
            return "";
        }
        List<String> left = new java.util.ArrayList<>(List.of(thing.split(" ")));
        StringBuilder amount = new StringBuilder();
        for (String word : normalizedQuery.split(" ")) {
            if (!left.remove(word)) {
                amount.append(amount.isEmpty() ? "" : " ").append(word);
            }
        }
        return amount.toString();
    }

    /** "kisele vode" as the dictionary has it: "kisela voda". */
    private String dictionaryForm(String normalizedQuery) {
        if (normalizedQuery.split(" ").length > 4) {
            return normalizedQuery;
        }
        return shoppingIntentResolver.resolveForms(normalizedQuery)
                .filter(form -> form.intent().exactAlias())
                .map(ShoppingIntentResolver.FormMatch::phrase)
                .orElse(normalizedQuery);
    }

    private static List<Pattern> wordStems(String normalizedQuery) {
        return java.util.Arrays.stream(normalizedQuery.split(" "))
                .filter(word -> word.length() >= 3 && !JOINING_WORDS.contains(word))
                .filter(word -> word.chars().anyMatch(Character::isLetter))
                .map(rs.pametnakupovina.backend.matching.SerbianWordForms::stem)
                .distinct()
                .map(stem -> Pattern.compile("(?:^| )" + Pattern.quote(stem)))
                .toList();
    }

    private int missingWords(List<Pattern> queryWords, CanonicalProductSearchRow row) {
        if (queryWords.size() < 2) {
            return 0;
        }
        String name = productNameNormalizer.normalize(row.name());
        return (int) queryWords.stream().filter(word -> !word.matcher(name).find()).count();
    }

    /**
     * Each product's nearest shop. How far each chain is from here is the
     * same for every search from this place, so it is asked once in five
     * minutes: twenty searches from one place measured the shops of the
     * whole city twenty times (proba 5.11.2026: 2,15 s cold, 0,53 s warm).
     */
    private Map<Long, Double> nearestMeters(List<CanonicalProductSearchRow> rows, Map<Long, Double> chains) {
        if (rows.isEmpty() || chains.isEmpty()) {
            return Map.of();
        }
        return CanonicalProductSearchRepository.nearestStoreMeters(
                searchRepository.chainsSelling(
                        rows.stream().map(CanonicalProductSearchRow::productFamilyId).distinct().toList()),
                chains);
    }

    /** How far each chain's nearest shop is, within 20 km of here. */
    private Map<Long, Double> chainMeters(PreciseLocation near) {
        // A place is part of a key only rounded, and five minutes at most.
        return near.isRough()
                ? memo.rememberShared(
                        List.of("nearestChains", near.latitude(), near.longitude()),
                        () -> searchRepository.nearestChainMeters(near.latitude(), near.longitude()))
                : searchRepository.nearestChainMeters(near.latitude(), near.longitude());
    }

    /**
     * 1 kad je lokacija poznata, oko nje ima radnji, a ovaj proizvod ne
     * prodaje nijedna od njih. Bez lokacije, ili tamo gde u krugu od 20 km
     * nema nijedne radnje, svi su jednaki i ovo ne menja redosled.
     */
    static int farOnly(Map<Long, Double> nearestMeters, Long productFamilyId) {
        if (nearestMeters.isEmpty()) {
            return 0;
        }
        return nearestMeters.containsKey(productFamilyId) ? 0 : 1;
    }

    /**
     * Pojas udaljenosti, ne metri: 300 m i 900 m su isto „blizu", pa unutar
     * pojasa i dalje odlučuje koliko naziv odgovara upitu.
     */
    private static Map<Long, Integer> bands(Map<Long, Double> nearestMeters) {
        return nearestMeters.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, entry -> band(entry.getValue())));
    }

    private static int band(double meters) {
        return meters <= 2_000 ? 0 : meters <= 5_000 ? 1 : meters <= 10_000 ? 2 : 3;
    }

    private List<CanonicalProductSearchRow> findRows(
            String normalizedQuery,
            String validEan,
            boolean includeWithoutPrice
    ) {
        // Twenty people searching at once queued on two cores (median 2.4 s,
        // peti test 1.11.2026); the same words now cost the query once.
        List<CanonicalProductSearchRow> candidates = memo.rememberLarge(
                List.of(CatalogMemo.SEARCH_CANDIDATES, normalizedQuery, validEan == null ? "" : validEan),
                () -> inTurn(() -> searchRepository.findCandidates(normalizedQuery, validEan)));
        return candidates
                .stream()
                .filter(row -> includeWithoutPrice
                        || row.hasUsablePrice()
                        || row.exactEanMatch())
                .toList();
    }

    <T> T inTurn(Supplier<T> lookup) {
        databaseTurns.acquireUninterruptibly();
        try {
            return lookup.get();
        } finally {
            databaseTurns.release();
        }
    }

    /**
     * One letter matched nearly the whole catalogue and took seven seconds,
     * so a search asks for two letters or digits. Matching a list item
     * (`candidates`) keeps working on whatever the item is called.
     */
    private static void requireSearchableLength(String query) {
        long letters = query.codePoints()
                .filter(Character::isLetterOrDigit)
                .limit(MIN_SEARCH_LETTERS)
                .count();
        if (letters < MIN_SEARCH_LETTERS) {
            throw new FieldRefusal(
                    "query",
                    "Upiši bar " + MIN_SEARCH_LETTERS + " slova ili broja."
            );
        }
    }

    private void validate(String query, int page, int limit) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException(
                    "Parametar query ne sme biti prazan"
            );
        }

        if (query.length() > MAX_QUERY_LENGTH) {
            throw new IllegalArgumentException(
                    "Parametar query ne sme biti duži od 500 znakova"
            );
        }

        if (page < 0) {
            throw new IllegalArgumentException(
                    "Broj stranice ne sme biti negativan"
            );
        }

        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException(
                    "Limit mora biti između 1 i 100"
            );
        }
    }

    // Someone who types "mleko" wants milk, not chocolate milk or a lotion
    // that shares the word, so products of that type lead. Only when the
    // query names nothing but the thing and perhaps a size: "cokoladno mleko"
    // already says more than the type does and is left to the text.
    private Optional<ShoppingIntentResolver.ResolvedShoppingIntent> bareKind(String normalizedQuery) {
        return shoppingIntentResolver.resolve(normalizedQuery)
                .filter(intent -> PACKAGE_WORD.matcher(
                                (" " + normalizedQuery + " ").replace(
                                        " " + intent.normalizedAlias() + " ",
                                        " "
                                )
                        )
                        .replaceAll(" ")
                        .isBlank());
    }

    /**
     * "piletina" names chicken, but „Pileći batak“ in the big chains shares
     * no word with it: without the families of the kind, only small chains'
     * „Sveža piletina“ was found, far from the shopper.
     */
    private List<CanonicalProductSearchRow> withKindFamilies(
            List<CanonicalProductSearchRow> rows,
            String normalizedQuery,
            ShoppingIntentResolver.ResolvedShoppingIntent kind,
            boolean includeWithoutPrice
    ) {
        java.util.Set<Long> found = rows.stream()
                .map(CanonicalProductSearchRow::productFamilyId)
                .collect(Collectors.toSet());
        List<CanonicalProductSearchRow> kindFamilies = memo.rememberLarge(
                List.of("searchKindFamilies", normalizedQuery, kind.normalizedAlias()),
                () -> inTurn(() -> searchRepository.findKindFamilies(normalizedQuery, kind.normalizedAlias())));
        List<CanonicalProductSearchRow> more = kindFamilies
                .stream()
                .filter(row -> !found.contains(row.productFamilyId()))
                .filter(row -> includeWithoutPrice || row.hasUsablePrice())
                .toList();
        if (more.isEmpty()) {
            return rows;
        }
        List<CanonicalProductSearchRow> all = new java.util.ArrayList<>(rows);
        all.addAll(more);
        return all;
    }

    /**
     * Where the shopper is not known yet (step 1 comes before the location),
     * what many chains sell is more likely near them than what one small
     * chain sells: a band, like distance, so the name still decides within it.
     */
    private static Map<Long, Integer> spread(List<CanonicalProductSearchRow> rows) {
        return rows.stream().collect(Collectors.toMap(
                CanonicalProductSearchRow::productFamilyId,
                row -> row.chainCount() >= 5 ? 0 : row.chainCount() >= 2 ? 1 : 2,
                (left, right) -> left
        ));
    }

    private static int typeRank(
            Map<Long, Integer> typePriorities,
            CanonicalProductSearchRow row
    ) {
        return row.productTypeId() == null
                ? Integer.MAX_VALUE
                : typePriorities.getOrDefault(
                        row.productTypeId(),
                        Integer.MAX_VALUE
                );
    }

    private Map<Long, Integer> anotherAisle(
            List<CanonicalProductSearchRow> rows,
            String normalizedQuery
    ) {
        if (ANOTHER_AISLE_WORD.matcher(normalizedQuery).find()) {
            return Map.of();
        }
        return rows.stream()
                .filter(row -> ANOTHER_AISLE_WORD.matcher(
                        productNameNormalizer.normalize(row.name())).find())
                .collect(Collectors.toMap(
                        CanonicalProductSearchRow::productFamilyId,
                        row -> 1,
                        (left, right) -> left
                ));
    }

    private ScoredRow score(
            String normalizedQuery,
            Optional<ParsedQuantity> queryQuantity,
            CanonicalProductSearchRow row
    ) {
        BigDecimal score = row.exactEanMatch()
                ? EXACT_EAN_SCORE
                : productMatchScorer.score(
                        normalizedQuery,
                        queryQuantity,
                        row.nameSimilarity(),
                        row.brand(),
                        row.quantityValue(),
                        row.baseUnit()
                ).totalScore();

        return new ScoredRow(row, score);
    }

    private CanonicalProductSearchItem toItem(
            ScoredRow scoredRow,
            List<ProductRetailerAvailability> availability,
            List<String> knownRetailers,
            Double nearestStoreMeters
    ) {
        CanonicalProductSearchRow row = scoredRow.source();

        return new CanonicalProductSearchItem(
                row.productFamilyId(),
                row.canonicalProductId(),
                row.name(),
                row.brand(),
                row.barcode(),
                row.quantityValue(),
                row.baseUnit(),
                row.categoryCode(),
                row.categoryName(),
                row.variantCount(),
                availability,
                scoredRow.score(),
                row.hasUsablePrice(),
                knownRetailers,
                row.packageCount(),
                nearestStoreMeters
        );
    }

    private record RankedQuery(
            String correctedQuery,
            List<ScoredRow> rows,
            Map<Long, Double> nearestMeters,
            // How far each chain's nearest shop is: the page's availability
            // reads it again without a second look at the map.
            Map<Long, Double> chainMeters
    ) {
    }

    private record ScoredRow(
            CanonicalProductSearchRow source,
            BigDecimal score
    ) {
    }
}
