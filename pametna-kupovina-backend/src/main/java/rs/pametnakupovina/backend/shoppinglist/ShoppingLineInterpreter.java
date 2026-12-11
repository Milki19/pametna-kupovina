package rs.pametnakupovina.backend.shoppinglist;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import rs.pametnakupovina.backend.market.MarketRepository;
import rs.pametnakupovina.backend.matching.PieceMassCatalog;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads one written line the way a shopper means it. A kind of product, alone
 * or with a brand and an amount ("Pivo Zaječarsko 0.5"), is a choice among
 * offers. Anything else names one product and keeps its size for the search
 * ("Plantaže smederevka belo vino 1l"). The phone sends pasted lines here too,
 * so a line reads the same wherever it was typed.
 */
@Component
public class ShoppingLineInterpreter {

    private static final BigDecimal ONE_THOUSAND = BigDecimal.valueOf(1000);

    /** A bare whole number up to this counts packages; a larger one is a size. */
    private static final BigDecimal MAX_BARE_COUNT = BigDecimal.valueOf(30);

    /** "jaja 10" means ten eggs, not ten cartons; "2x jaja" stays two cartons. */
    private static final BigDecimal MIN_COUNT_OF_PIECES = BigDecimal.valueOf(4);

    /** "limun 1 kom": a count of one written out, not just "limun". */
    private static final Pattern PIECE_WORD = Pattern.compile(
            "(?iu)(?<![\\p{L}])(kom(ad[a-z]*)?|ком(ад[а-я]*)?|pcs)(?![\\p{L}])");

    private final ShoppingListTextParser parser;
    private final ShoppingIntentResolver intentResolver;
    private final ProductNameNormalizer normalizer;
    /** What one piece of the list word weighs, where pieces are counted (V156). */
    private final Function<String, Optional<BigDecimal>> gramsPerPiece;

    public ShoppingLineInterpreter(
            ShoppingListTextParser parser,
            ShoppingIntentResolver intentResolver,
            ProductNameNormalizer normalizer
    ) {
        this(parser, intentResolver, normalizer, word -> Optional.empty());
    }

    @Autowired
    public ShoppingLineInterpreter(
            ShoppingListTextParser parser,
            ShoppingIntentResolver intentResolver,
            ProductNameNormalizer normalizer,
            PieceMassCatalog pieceMasses,
            MarketRepository markets
    ) {
        this(parser, intentResolver, normalizer,
                word -> pieceMasses.gramsPerPiece(markets.defaultMarket(), null, null, word));
    }

    ShoppingLineInterpreter(
            ShoppingListTextParser parser,
            ShoppingIntentResolver intentResolver,
            ProductNameNormalizer normalizer,
            Function<String, Optional<BigDecimal>> gramsPerPiece
    ) {
        this.parser = parser;
        this.intentResolver = intentResolver;
        this.normalizer = normalizer;
        this.gramsPerPiece = gramsPerPiece;
    }

    public InterpretedLine interpret(String rawLine) {
        return interpret(parser.parseLine(rawLine));
    }

    public InterpretedLine interpret(ParsedShoppingListLine line) {
        ParsedShoppingListLine turned = turnedAround(line);
        return interpretAsWritten(turned == null ? line : turned);
    }

    /**
     * "voda kisela", "luk crni": two words a list writes the other way round
     * from the dictionary. Read as written, "voda kisela 6x1,5l" was the
     * brand "voda" of the kind "kisela" and had no price (temeljni test
     * 11.12.2026). Only when the words as written are no kind of their own
     * and the other order is one exactly.
     */
    private ParsedShoppingListLine turnedAround(ParsedShoppingListLine line) {
        String name = line.name() == null ? "" : line.name().trim();
        String[] words = name.split("\\s+");
        if (words.length != 2 || !words[0].chars().allMatch(Character::isLetter)
                || !words[1].chars().allMatch(Character::isLetter)) {
            return null;
        }
        if (intentResolver.resolve(name).filter(ShoppingIntentResolver.ResolvedShoppingIntent::exactAlias).isPresent()) {
            return null;
        }
        String other = words[1] + " " + words[0];
        boolean exact = intentResolver.resolve(other)
                .filter(ShoppingIntentResolver.ResolvedShoppingIntent::exactAlias).isPresent()
                || intentResolver.resolveForms(other)
                .filter(found -> found.intent().exactAlias()).isPresent();
        if (!exact) {
            return null;
        }
        String withAmount = line.nameWithAmount() != null && line.nameWithAmount().startsWith(name)
                ? other + line.nameWithAmount().substring(name.length())
                : line.nameWithAmount();
        return new ParsedShoppingListLine(other, line.rawInput(), line.quantity(), line.targetQuantity(),
                line.baseUnit(), withAmount, line.bareNumber(), line.piecesInPack(), line.packsNamed());
    }

    private InterpretedLine interpretAsWritten(ParsedShoppingListLine line) {
        // A number can be part of the kind itself: "3 u 1" is instant coffee.
        if (line.bareNumber() != null) {
            var whole = intentResolver.resolve(line.nameWithAmount())
                    .filter(ShoppingIntentResolver.ResolvedShoppingIntent::exactAlias);
            if (whole.isPresent()) {
                return choice(line.nameWithAmount(), line.nameWithAmount(), whole.get(),
                        null, line.quantity(), null, null);
            }
        }

        String name = line.name();
        ShoppingIntentResolver.ResolvedShoppingIntent intent =
                intentResolver.resolve(name).orElse(null);
        // The words as a dictionary has them, where the kind sits among them:
        // "mlevenog mesa" holds "meso" only once read as "mleveno meso".
        String kindPhrase = name;
        // The same words as the shopper writes them, for the list to show.
        String kindWords = name;

        if (intent == null || !intent.exactAlias()) {
            Optional<ShoppingIntentResolver.FormMatch> form =
                    intentResolver.resolveForms(name);
            // The kind as the shopper writes it, not as the dictionary keeps
            // it: "mlevenog mesa" was shown as "Kategorija mlevenog meso"
            // and "mleka 2,8%" as "Kategorija mleko 2 8" (peti test,
            // 1.11.2026). Read again, the words are the same.
            if (form.isPresent() && form.get().intent().exactAlias()) {
                name = respelled(name, form.get().phrase());
                kindPhrase = form.get().phrase();
                kindWords = name;
                intent = form.get().intent();
            } else if (intent == null && form.isPresent()) {
                intent = form.get().intent();
                kindPhrase = form.get().phrase();
                kindWords = respelled(name, kindPhrase);
            }
        }

        if (intent == null) {
            return byNameIfAny(line)
                    .or(() -> respelledLine(line))
                    .orElseGet(() -> product(line));
        }

        BigDecimal packages = line.quantity();
        BigDecimal target = line.targetQuantity();
        String unit = line.baseUnit();

        // "mleko 2" and "10 jaja" count packages. "Kisela voda 1.75" can only
        // be litres for something sold by volume, while "Vrat 1,5" could be
        // kilograms or pieces, so it stays unread.
        if (line.bareNumber() != null) {
            if (isCount(line.bareNumber())) {
                packages = packages.multiply(line.bareNumber());
            } else if (intentResolver.kindSaysPercent(intent.shoppingIntentId(), line.bareNumber())) {
                // "mleko 2,8" is 2,8 % milk, read as "mleko 2,8%" is: it was
                // 2,8 l of any milk (provera uživo 5.11.2026).
                return interpret(new ParsedShoppingListLine(
                        line.nameWithAmount() + "%", line.rawInput(), line.quantity()));
            } else if ("ml".equals(intent.defaultBaseUnit())) {
                target = line.bareNumber().multiply(ONE_THOUSAND).stripTrailingZeros();
                unit = "ml";
            } else if ("g".equals(intent.defaultBaseUnit()) && kilograms(line.bareNumber())) {
                // "svinjski vrat 1,5": half a piece of meat is no count, so a
                // kind weighed out reads it as kilograms. It was one product
                // nobody sells, and left the plan (provera spiska 11.12.2026).
                target = line.bareNumber().multiply(ONE_THOUSAND).stripTrailingZeros();
                unit = "g";
            } else if ("g".equals(intent.defaultBaseUnit()) && grams(line.bareNumber())) {
                // "sir 500": grams, the way a cheese is weighed.
                target = line.bareNumber().stripTrailingZeros();
                unit = "g";
            } else {
                // The kind is known, the number is not: the kind, any amount,
                // with the number still in its name for the shopper to read.
                return choice(line.nameWithAmount(), name, intent, null, packages, null, null);
            }
        }

        // "kese za zamrzivač 3l": a bag's litres or kilograms are what it
        // holds, not how much to buy (V166), so the size is a word its name
        // says. Read as 3 l of bags, the line found no bag with a price.
        String size = null;
        if (target != null && ("ml".equals(unit) || "g".equals(unit))
                && intentResolver.kindHoldsItsSize(intent.shoppingIntentId())) {
            size = sizeWords(target, unit);
            target = null;
            unit = null;
        }

        // Something counted by the piece and sold in cartons: "jaja 10 kom"
        // asks for ten eggs, however many fit in one shop's carton. "4
        // kutije jaja" names the cartons themselves (V157).
        if ("piece".equals(intent.defaultBaseUnit())
                && !line.packsNamed()
                && target == null
                && packages.compareTo(MIN_COUNT_OF_PIECES) >= 0
                && packages.stripTrailingZeros().scale() <= 0) {
            target = packages;
            unit = "piece";
            packages = BigDecimal.ONE;
        }

        // "limun 3", "3 limuna", "avokado 2 kom": fruit and vegetables
        // counted are pieces, never kilograms weighed out. "limun 3" was
        // 3 kg for 389,97 RSD and "avokado 2" 1,5 kg (šesti test, 6.11.2026).
        // Only a word whose piece has a mass: the plan weighs the pieces
        // for a shop that sells by the kilogram (V156).
        if (target == null
                && countWritten(line, packages)
                && packages.stripTrailingZeros().scale() <= 0
                && gramsPerPiece.apply(intent.normalizedAlias()).isPresent()) {
            target = packages;
            unit = "piece";
            packages = BigDecimal.ONE;
        }

        if (intent.exactAlias()) {
            String named = WantedWords.pattern(name, null, normalizer);
            if (named != null && intentResolver.kindIsBarelyTyped(intent.shoppingIntentId(), named)) {
                return kindByName(line);
            }
            return choice(withSize(name, size), withSize(name, size), intent, null, packages, target, unit);
        }

        // "parmezan salama" names salami, not parmesan: what the kind's own
        // rules leave out is looked for by name.
        if (intentResolver.wordsLeaveTheKind(intent.shoppingIntentId(),
                wordsBeside(kindPhrase, intent.normalizedAlias()))) {
            return kindByName(line);
        }

        // A brand only where products of the kind are sold under it: "krem
        // sir" is cream cheese and "vanilin šećer" vanilla sugar, not the
        // brands "Krem" and "Vanilin" (provera uživo 23.10.).
        long kind = intent.shoppingIntentId();
        Optional<CategoryAndBrand> split =
                brandBesideCategory(kindPhrase, intent.normalizedAlias())
                        .filter(found -> intentResolver.kindHasProductsOfBrand(kind, found.brand()))
                        // Brackets hold a note or a property: "hrana za mačke
                        // (granule)" is dry cat food, not the brand "Granule"
                        // (šesti test, 6.11.2026). Only a brand the kind's
                        // products do not say under other brands stays one:
                        // "kafa (Grand)" is Grand coffee.
                        .filter(found -> !found.inBrackets()
                                || !intentResolver.wordsDescribeTheKind(kind, found.brand()));

        if (split.isEmpty()) {
            // "feta sir", "mleko 3,2%", "šampon za decu": the kind, and what
            // the plan looks for among its products. Only where some product
            // of the kind says it: "toaletna voda" is no water.
            String wanted = WantedWords.pattern(kindPhrase, intent.normalizedAlias(), normalizer);
            // Nothing beyond the kind ("jaja kom"), or only a size the shops
            // may not write ("6 jaja L"): still the kind, not any product
            // whose name says the word. "6 jaja L" became six organic eggs
            // for 400 RSD (peti test, 1.11.2026).
            if (wanted == null
                    || intentResolver.kindHasProductsMatching(intent.shoppingIntentId(), wanted)
                    || WantedWords.pattern(WantedWords.withoutSizeLetters(kindPhrase),
                            intent.normalizedAlias(), normalizer) == null) {
                return choice(withSize(name, size), withSize(kindWords, size), intent, null, packages, target, unit);
            }
            // The kind first and a word after it that no product of the kind
            // and no name says: still the kind, and the plan says what it
            // found instead. "šunka narezana 200g" was one product nobody
            // sells and left the plan (provera spiska 11.12.2026). Words
            // before the kind ("Plantaže smederevka belo vino") name one
            // product, as before.
            Optional<InterpretedLine> named = byNameIfAny(line);
            if (named.isPresent()) {
                return named.get();
            }
            if (normalizer.normalize(kindPhrase).startsWith(intent.normalizedAlias() + " ")) {
                return choice(withSize(name, size), withSize(kindWords, size), intent, null, packages, target, unit);
            }
            return product(line);
        }

        return choice(
                withSize(name, size),
                withSize(split.get().category(), size),
                intent,
                split.get().brand(),
                packages,
                target,
                unit
        );
    }

    private static boolean countWritten(ParsedShoppingListLine line, BigDecimal packages) {
        return line.bareNumber() != null
                || packages.compareTo(BigDecimal.ONE) != 0
                || (line.rawInput() != null && PIECE_WORD.matcher(line.rawInput()).find());
    }

    /** "1,5", "0,75": a weight in kilograms, never a count. */
    private static boolean kilograms(BigDecimal number) {
        return number.stripTrailingZeros().scale() > 0
                && number.signum() > 0
                && number.compareTo(BigDecimal.TEN) < 0;
    }

    /** "500", "250": grams, too many to be packages. */
    private static boolean grams(BigDecimal number) {
        return number.stripTrailingZeros().scale() <= 0
                && number.compareTo(BigDecimal.valueOf(50)) >= 0
                && number.compareTo(BigDecimal.valueOf(5000)) <= 0;
    }

    private static boolean isCount(BigDecimal number) {
        return number.stripTrailingZeros().scale() <= 0
                && number.signum() > 0
                && number.compareTo(MAX_BARE_COUNT) <= 0;
    }

    /**
     * What no dictionary knows ("tortilje", "vlažne maramice", "hrana za
     * pse") is any product whose name says its words, as "Neka aplikacija
     * izabere" does, without a click (izveštaj 20.10.2026). Only where such
     * products have a price; anything else is looked up as one product.
     */
    private InterpretedLine kindByName(ParsedShoppingListLine line) {
        return byNameIfAny(line).orElseGet(() -> product(line));
    }

    /**
     * "mlko" read as "mleko": the line again with a misspelled word as the
     * dictionary has it, where that finds a kind (SpellingFix). The amount
     * and the count stay as written.
     */
    private Optional<InterpretedLine> respelledLine(ParsedShoppingListLine line) {
        java.util.Set<String> words = intentResolver.kindWords();
        if (words == null) {
            return Optional.empty();
        }
        return SpellingFix.fix(line.name(), words)
                .map(fixed -> new ParsedShoppingListLine(
                        fixed,
                        line.rawInput(),
                        line.quantity(),
                        line.targetQuantity(),
                        line.baseUnit(),
                        SpellingFix.fix(line.nameWithAmount(), words).orElse(line.nameWithAmount()),
                        line.bareNumber(),
                        line.piecesInPack(),
                        line.packsNamed()))
                .filter(fixed -> intentResolver.resolve(fixed.name()).isPresent()
                        || intentResolver.resolveForms(fixed.name()).isPresent())
                .map(this::interpret)
                .filter(read -> read.matchingRule() == ShoppingItemRule.FLEXIBLE_CATEGORY);
    }

    private Optional<InterpretedLine> byNameIfAny(ParsedShoppingListLine line) {
        String written = line.name() == null ? "" : line.name().trim();
        // "pelene za bebu": diapers are for babies whether or not their
        // names say it, so the purpose is dropped where nothing says it.
        for (String name : List.of(written, ShoppingListTextParser.withoutPurpose(written))) {
            if (name.isBlank()) {
                continue;
            }
            BigDecimal packages = line.quantity();
            String words = name;
            if (line.bareNumber() != null) {
                // "pelene 4" is size four where diapers say it; "tortilje 2"
                // two packs.
                String withNumber = name + " " + line.bareNumber().toPlainString();
                String numbered = WantedWords.pattern(withNumber, null, normalizer);
                if (numbered != null && intentResolver.productsMatch(numbered)) {
                    words = withNumber;
                } else if (isCount(line.bareNumber())) {
                    packages = packages.multiply(line.bareNumber());
                } else {
                    continue;
                }
            }
            String wanted = WantedWords.pattern(words, null, normalizer);
            if (wanted != null && intentResolver.productsMatch(wanted)) {
                return Optional.of(byName(line, written.equals(name) ? words : written, words, packages));
            }
            if (written.equals(ShoppingListTextParser.withoutPurpose(written))) {
                break;
            }
        }
        return Optional.empty();
    }

    private InterpretedLine byName(
            ParsedShoppingListLine line,
            String name,
            String words,
            BigDecimal packages
    ) {
        BigDecimal target = line.targetQuantity();
        // "kese za smeće 60l" asks for 60-litre bin bags: products that hold
        // what they say are no amount to buy (V166). Read as 60 l of bags it
        // had no price (proba V166, 11.11.2026).
        if (target != null && target.signum() > 0
                && ("ml".equals(line.baseUnit()) || "g".equals(line.baseUnit()))) {
            String found = WantedWords.pattern(words, null, normalizer);
            if (found != null && intentResolver.namesHoldTheirSize(found)) {
                String size = sizeWords(target, line.baseUnit());
                return new InterpretedLine(
                        withSize(name, size),
                        packages,
                        ShoppingItemRule.FLEXIBLE_CATEGORY,
                        withSize(words, size),
                        normalizer.normalize(withSize(words, size)),
                        null,
                        null,
                        null,
                        null
                );
            }
        }
        return new InterpretedLine(
                name,
                packages,
                ShoppingItemRule.FLEXIBLE_CATEGORY,
                words,
                normalizer.normalize(words),
                null,
                null,
                target != null && target.signum() > 0 ? target : null,
                target != null && target.signum() > 0 ? line.baseUnit() : null
        );
    }

    /** "60 l", "1,5 l", "500 ml", "3 kg": a size as product names write it. */
    static String sizeWords(BigDecimal amount, String unit) {
        boolean whole = amount.compareTo(ONE_THOUSAND) >= 0;
        BigDecimal shown = whole ? amount.divide(ONE_THOUSAND) : amount;
        String number = shown.stripTrailingZeros().toPlainString().replace('.', ',');
        String written = "ml".equals(unit) ? (whole ? "l" : "ml") : (whole ? "kg" : "g");
        return number + " " + written;
    }

    private static String withSize(String words, String size) {
        return size == null || words == null ? words : words + " " + size;
    }

    /**
     * The dictionary's form in the shopper's own letters: "brašna T-500"
     * read as "brasno t 500" is shown as "brašno T-500", "kisele vode" as
     * "kisela voda". Only the endings change.
     */
    static String respelled(String written, String phrase) {
        java.util.regex.Matcher words = java.util.regex.Pattern
                .compile("\\p{L}+").matcher(written);
        List<String> forms = new ArrayList<>(List.of(phrase.split(" ")));
        StringBuilder result = new StringBuilder();
        int last = 0;
        while (words.find()) {
            String word = words.group();
            String folded = rs.pametnakupovina.backend.matching.SerbianTextTransliterator
                    .toLatinAsciiLowercase(word);
            String form = forms.stream()
                    .filter(candidate -> sharesStem(folded, candidate))
                    .findFirst()
                    .orElse(null);
            result.append(written, last, words.start());
            if (form == null || form.equals(folded) || folded.length() != word.length()) {
                result.append(form == null || folded.length() == word.length() ? word : form);
            } else {
                int same = 0;
                while (same < folded.length() && same < form.length()
                        && folded.charAt(same) == form.charAt(same)) {
                    same++;
                }
                result.append(word, 0, same).append(form.substring(same));
            }
            if (form != null) {
                forms.remove(form);
            }
            last = words.end();
        }
        result.append(written.substring(last));
        return result.toString().trim();
    }

    private static boolean sharesStem(String word, String form) {
        int same = 0;
        while (same < word.length() && same < form.length()
                && word.charAt(same) == form.charAt(same)) {
            same++;
        }
        return same == word.length() && same == form.length()
                || same >= Math.max(1, Math.min(word.length(), form.length()) - 2);
    }

    private InterpretedLine product(ParsedShoppingListLine line) {
        return new InterpretedLine(
                line.nameWithAmount(),
                line.quantity(),
                ShoppingItemRule.EXACT_PRODUCT,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    private InterpretedLine choice(
            String name,
            String category,
            ShoppingIntentResolver.ResolvedShoppingIntent intent,
            String brand,
            BigDecimal packages,
            BigDecimal target,
            String unit
    ) {
        boolean carriesAmount = target != null
                && target.compareTo(BigDecimal.ZERO) > 0;

        return new InterpretedLine(
                name,
                packages,
                ShoppingItemRule.FLEXIBLE_CATEGORY,
                category,
                intent.normalizedAlias(),
                intent.shoppingIntentId(),
                brand,
                carriesAmount ? target : null,
                carriesAmount ? unit : null
        );
    }

    /** The normalized words of the phrase other than the kind's own. */
    private String wordsBeside(String phrase, String normalizedAlias) {
        List<String> tokens = new ArrayList<>(List.of(normalizer.normalize(phrase).split(" ")));
        List<String> aliasTokens = List.of(normalizedAlias.split(" "));
        int start = Collections.indexOfSubList(tokens, aliasTokens);
        if (start >= 0) {
            tokens.subList(start, start + aliasTokens.size()).clear();
        }
        tokens.removeIf(String::isBlank);
        return String.join(" ", tokens);
    }

    /**
     * The words left beside the kind of product, when they are exactly a
     * brand: "Pivo Zaječarsko" is beer of that brand, while "Plantaže
     * smederevka belo vino" also names a grape and stays one product.
     */
    private Optional<CategoryAndBrand> brandBesideCategory(
            String name,
            String normalizedAlias
    ) {
        String[] words = name.trim().split("\\s+");
        List<String> tokens = new ArrayList<>();
        List<Integer> wordOfToken = new ArrayList<>();

        for (int index = 0; index < words.length; index++) {
            for (String token : normalizer.normalize(words[index]).split(" ")) {
                if (!token.isBlank()) {
                    tokens.add(token);
                    wordOfToken.add(index);
                }
            }
        }

        List<String> aliasTokens = List.of(normalizedAlias.split(" "));
        int start = Collections.indexOfSubList(tokens, aliasTokens);

        if (start < 0) {
            return Optional.empty();
        }

        int end = start + aliasTokens.size();
        int firstWord = wordOfToken.get(start);
        int lastWord = wordOfToken.get(end - 1);

        // The kind of product has to be whole words, not half of one.
        if ((start > 0 && wordOfToken.get(start - 1) == firstWord)
                || (end < tokens.size() && wordOfToken.get(end) == lastWord)) {
            return Optional.empty();
        }

        List<String> brandWords = new ArrayList<>();
        List<String> categoryWords = new ArrayList<>();

        for (int index = 0; index < words.length; index++) {
            if (index >= firstWord && index <= lastWord) {
                categoryWords.add(words[index]);
            } else {
                brandWords.add(words[index]);
            }
        }

        String written = String.join(" ", brandWords);
        Matcher bracketed = BRACKETED.matcher(written);
        boolean inBrackets = bracketed.matches();
        String brand = inBrackets ? bracketed.group(1).trim() : written;

        if (brandWords.isEmpty() || brand.isEmpty() || !intentResolver.isKnownBrand(brand)) {
            return Optional.empty();
        }

        return Optional.of(new CategoryAndBrand(
                String.join(" ", categoryWords),
                brand,
                inBrackets
        ));
    }

    /** "(granule)", "(Grand)": the words beside the kind, all in one pair of brackets. */
    private static final Pattern BRACKETED = Pattern.compile("^\\(([^()]*)\\)$");

    private record CategoryAndBrand(String category, String brand, boolean inBrackets) {
    }

    public record InterpretedLine(
            String name,
            BigDecimal quantity,
            ShoppingItemRule matchingRule,
            String category,
            String normalizedCategory,
            Long shoppingIntentId,
            String requiredBrand,
            BigDecimal targetQuantity,
            String baseUnit
    ) {
    }
}
