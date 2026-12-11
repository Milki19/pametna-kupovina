package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;
import rs.pametnakupovina.backend.matching.ProductNameNormalizer;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The owner's slava list, line by line: what is a choice among offers and
 * what names one product.
 */
class ShoppingLineInterpreterTest {

    private final ShoppingIntentResolver resolver =
            mock(ShoppingIntentResolver.class);

    private final ShoppingLineInterpreter interpreter =
            new ShoppingLineInterpreter(
                    new ShoppingListTextParser(),
                    resolver,
                    new ProductNameNormalizer()
            );

    private final java.util.Map<String, String> units = new java.util.LinkedHashMap<>();

    {
        // The dictionary's own reading of word forms, as the database does it.
        when(resolver.resolveForms(anyString())).thenAnswer(call -> {
            String normalized = new ProductNameNormalizer().normalize(call.getArgument(0));
            List<String> candidates = rs.pametnakupovina.backend.matching.SerbianWordForms
                    .phraseCandidates(normalized);
            for (String candidate : candidates) {
                if (units.containsKey(candidate)) {
                    return Optional.of(new ShoppingIntentResolver.FormMatch(
                            new ShoppingIntentResolver.ResolvedShoppingIntent(
                                    7L, "CODE", "Naziv", candidate, true, units.get(candidate)),
                            candidate));
                }
            }
            return Optional.empty();
        });
    }

    private void kind(String written, String alias, boolean exact, String unit) {
        when(resolver.resolve(written)).thenReturn(Optional.of(
                new ShoppingIntentResolver.ResolvedShoppingIntent(
                        7L, "CODE", "Naziv", alias, exact, unit
                )
        ));
        if (exact) {
            units.put(alias, unit);
        }
    }

    @Test
    void aBrandBesideTheKindOfProductNarrowsTheChoice() {
        kind("Pivo Zaječarsko", "pivo", false, "ml");
        when(resolver.isKnownBrand("Zaječarsko")).thenReturn(true);
        when(resolver.kindHasProductsOfBrand(anyLong(), eq("Zaječarsko"))).thenReturn(true);

        var line = interpreter.interpret("Pivo Zaječarsko 0.5");

        assertThat(line.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(line.name()).isEqualTo("Pivo Zaječarsko");
        assertThat(line.category()).isEqualTo("Pivo");
        assertThat(line.normalizedCategory()).isEqualTo("pivo");
        assertThat(line.requiredBrand()).isEqualTo("Zaječarsko");
        assertThat(line.targetQuantity()).isEqualByComparingTo("500");
        assertThat(line.baseUnit()).isEqualTo("ml");
    }

    @Test
    void aBareNumberIsLitresOnlyForSomethingSoldByVolume() {
        kind("Kisela voda", "kisela voda", true, "ml");
        var water = interpreter.interpret("Kisela voda 1.75");
        assertThat(water.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(water.targetQuantity()).isEqualByComparingTo("1750");

        // A kind with no usual unit: the kind, any amount, the number left
        // in its name. It was one product nobody sells (provera spiska 11.12.).
        kind("Vrat", "vrat", true, null);
        var neck = interpreter.interpret("Vrat 1,5");
        assertThat(neck.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(neck.name()).isEqualTo("Vrat 1,5");
        assertThat(neck.category()).isEqualTo("Vrat");
        assertThat(neck.targetQuantity()).isNull();
    }

    @Test
    void aDecimalBesideAKindWeighedOutIsKilograms() {
        kind("svinjski vrat", "svinjski vrat", true, "g");
        var neck = interpreter.interpret("svinjski vrat 1,5");
        assertThat(neck.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(neck.name()).isEqualTo("svinjski vrat");
        assertThat(neck.targetQuantity()).isEqualByComparingTo("1500");
        assertThat(neck.baseUnit()).isEqualTo("g");
        assertThat(neck.quantity()).isEqualByComparingTo("1");

        kind("sir", "sir", true, "g");
        var cheese = interpreter.interpret("sir 500");
        assertThat(cheese.targetQuantity()).isEqualByComparingTo("500");
        assertThat(cheese.baseUnit()).isEqualTo("g");

        // A whole number up to 30 still counts packages.
        assertThat(interpreter.interpret("sir 2").quantity()).isEqualByComparingTo("2");
    }

    @Test
    void wordsNoProductSaysStillLeaveTheKind() {
        // "šunka narezana 200g" left the plan as one product nobody sells
        // (provera spiska 11.12.2026): the kind stays, with its amount.
        kind("šunka narezana", "sunka", false, "g");

        var ham = interpreter.interpret("šunka narezana 200g");

        assertThat(ham.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(ham.normalizedCategory()).isEqualTo("sunka");
        assertThat(ham.category()).isEqualTo("šunka narezana");
        assertThat(ham.targetQuantity()).isEqualByComparingTo("200");
        assertThat(ham.baseUnit()).isEqualTo("g");
    }

    @Test
    void twoWordsTheOtherWayRoundAreTheKind() {
        // "voda kisela 6x1,5l" was the brand "voda" of the kind "kisela"
        // (temeljni test 11.12.2026).
        kind("kisela voda", "kisela voda", true, "ml");

        var water = interpreter.interpret("voda kisela 6x1,5l");

        assertThat(water.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(water.normalizedCategory()).isEqualTo("kisela voda");
        assertThat(water.requiredBrand()).isNull();
        assertThat(water.quantity()).isEqualByComparingTo("6");
        assertThat(water.targetQuantity()).isEqualByComparingTo("1500");
    }

    @Test
    void aLetterOffAKindIsThatKind() {
        kind("mleko", "mleko", true, "ml");
        when(resolver.kindWords()).thenReturn(java.util.Set.of("mleko", "meso", "jogurt"));

        var milk = interpreter.interpret("mlko 2");

        assertThat(milk.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(milk.normalizedCategory()).isEqualTo("mleko");
        assertThat(milk.quantity()).isEqualByComparingTo("2");

        // Nothing that close: still a product search with what was written.
        var unknown = interpreter.interpret("tortilje");
        assertThat(unknown.matchingRule()).isEqualTo(ShoppingItemRule.EXACT_PRODUCT);
    }

    @Test
    void wordsThatAreNotABrandNameOneProductAndKeepTheSize() {
        kind("Plantaže smederevka belo vino", "belo vino", false, "ml");
        when(resolver.isKnownBrand(anyString())).thenReturn(false);

        var wine = interpreter.interpret("Plantaže smederevka belo vino 1l");

        assertThat(wine.matchingRule()).isEqualTo(ShoppingItemRule.EXACT_PRODUCT);
        assertThat(wine.name()).isEqualTo("Plantaže smederevka belo vino 1l");
        assertThat(wine.requiredBrand()).isNull();
    }

    @Test
    void aColourOfWineWithABrandIsThatBrandsWine() {
        kind("Rubin roze", "roze", false, "ml");
        when(resolver.isKnownBrand("Rubin")).thenReturn(true);
        when(resolver.kindHasProductsOfBrand(anyLong(), eq("Rubin"))).thenReturn(true);

        var wine = interpreter.interpret("Rubin roze 1l");

        assertThat(wine.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(wine.category()).isEqualTo("roze");
        assertThat(wine.requiredBrand()).isEqualTo("Rubin");
        assertThat(wine.targetQuantity()).isEqualByComparingTo("1000");
    }

    @Test
    void wordsTheKindsRulesLeaveOutAreLookedForByName() {
        // "parmezan salama" became Zanetti parmesan (proba na kopiji 1.11.2026).
        kind("parmezan salama", "parmezan", false, null);
        when(resolver.wordsLeaveTheKind(7L, "salama")).thenReturn(true);

        var salami = interpreter.interpret("parmezan salama");

        assertThat(salami.normalizedCategory()).isNotEqualTo("parmezan");
        assertThat(salami.name()).isEqualTo("parmezan salama");
    }

    @Test
    void anUnknownLineIsAProductSearchWithEverythingThatWasWritten() {
        when(resolver.resolve(anyString())).thenReturn(Optional.empty());

        var plates = interpreter.interpret("2x Plastični tanjiri");

        assertThat(plates.matchingRule()).isEqualTo(ShoppingItemRule.EXACT_PRODUCT);
        assertThat(plates.name()).isEqualTo("Plastični tanjiri");
    }

    @Test
    void theKindHasToBeWholeWords() {
        // "pivo" inside "Pivo-Zaječarsko" is still a word of its own, but a
        // brand glued to it is not a separate brand.
        kind("Zaječarsko pivoo", "pivo", false, "ml");
        when(resolver.isKnownBrand(anyString())).thenReturn(true);

        assertThat(interpreter.interpret("Zaječarsko pivoo").matchingRule())
                .isEqualTo(ShoppingItemRule.EXACT_PRODUCT);
    }

    @Test
    void aBareWholeNumberCountsPackages() {
        kind("mleko", "mleko", true, "ml");
        var milk = interpreter.interpret("mleko 2");
        assertThat(milk.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(milk.name()).isEqualTo("mleko");
        assertThat(milk.quantity()).isEqualByComparingTo("2");
        assertThat(milk.targetQuantity()).isNull();

        var counted = interpreter.interpret("2x mleko 3");
        assertThat(counted.quantity()).isEqualByComparingTo("6");
    }

    @Test
    void aNumberBesideOneProductStaysInItsName() {
        var plazma = interpreter.interpret("Plazma 300");
        assertThat(plazma.matchingRule()).isEqualTo(ShoppingItemRule.EXACT_PRODUCT);
        assertThat(plazma.name()).isEqualTo("Plazma 300");
        assertThat(plazma.quantity()).isEqualByComparingTo("1");

        var days = interpreter.interpret("7 Days kroasan");
        assertThat(days.matchingRule()).isEqualTo(ShoppingItemRule.EXACT_PRODUCT);
        assertThat(days.name()).isEqualTo("7 Days kroasan");
        assertThat(days.quantity()).isEqualByComparingTo("1");
    }

    @Test
    void eggsAreCountedOneByOneNotByTheCarton() {
        kind("jaja", "jaja", true, "piece");
        for (String written : List.of("jaja 10 kom", "10 jaja", "jaja 10")) {
            var eggs = interpreter.interpret(written);
            assertThat(eggs.quantity()).as(written).isEqualByComparingTo("1");
            assertThat(eggs.targetQuantity()).as(written).isEqualByComparingTo("10");
            assertThat(eggs.baseUnit()).as(written).isEqualTo("piece");
        }

        var cartons = interpreter.interpret("2x jaja");
        assertThat(cartons.quantity()).isEqualByComparingTo("2");
        assertThat(cartons.targetQuantity()).isNull();
    }

    @Test
    void aWordInTheGenitiveFindsItsKindOfProduct() {
        kind("mleko", "mleko", true, "ml");
        kind("krompir", "krompir", true, "g");
        kind("kisela voda", "kisela voda", true, "ml");

        var milk = interpreter.interpret("2 mleka");
        assertThat(milk.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(milk.name()).isEqualTo("mleko");
        assertThat(milk.quantity()).isEqualByComparingTo("2");

        var potatoes = interpreter.interpret("2 kg krompira");
        assertThat(potatoes.name()).isEqualTo("krompir");
        assertThat(potatoes.targetQuantity()).isEqualByComparingTo("2000");

        // Both words in the genitive (izveštaj 20.10.2026).
        var water = interpreter.interpret("1,5l kisele vode x2");
        assertThat(water.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(water.name()).isEqualTo("kisela voda");
        assertThat(water.quantity()).isEqualByComparingTo("2");
        assertThat(water.targetQuantity()).isEqualByComparingTo("1500");
    }

    @Test
    void aNumberThatIsPartOfTheKindStaysInIt() {
        kind("3 u 1", "3 u 1", true, "g");
        var coffee = interpreter.interpret("3 u 1");
        assertThat(coffee.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(coffee.name()).isEqualTo("3 u 1");
        assertThat(coffee.quantity()).isEqualByComparingTo("1");
    }

    @Test
    void aWordInTheAccusativeFindsItsKindOfProduct() {
        kind("jogurt", "jogurt", true, "g");
        kind("piletina", "piletina", true, "g");

        var yoghurt = interpreter.interpret("jogurte (3)");
        assertThat(yoghurt.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(yoghurt.name()).isEqualTo("jogurt");
        assertThat(yoghurt.quantity()).isEqualByComparingTo("3");

        var chicken = interpreter.interpret("piletinu oko 1kg");
        assertThat(chicken.name()).isEqualTo("piletina");
        assertThat(chicken.targetQuantity()).isEqualByComparingTo("1000");
    }

    @Test
    void theCountAfterANoteCountsPackages() {
        kind("pivo", "pivo", true, "ml");

        var beer = interpreter.interpret("pivo za utakmicu 6");

        assertThat(beer.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(beer.name()).isEqualTo("pivo");
        assertThat(beer.quantity()).isEqualByComparingTo("6");
        assertThat(beer.targetQuantity()).isNull();
    }
    @Test
    void wordsInBracketsThatProductsOfOtherBrandsSayAreAPropertyNotABrand() {
        // "(granule)" was read as the brand "Granule", and cat food had no
        // price (šesti test, 6.11.2026).
        kind("hrana za mačke (granule)", "hrana za macke", false, "g");
        // Some chain lists "Granule" as a brand, with or without brackets.
        when(resolver.isKnownBrand(anyString())).thenReturn(true);
        when(resolver.kindHasProductsOfBrand(anyLong(), anyString())).thenReturn(true);
        when(resolver.wordsDescribeTheKind(7L, "granule")).thenReturn(true);
        when(resolver.kindHasProductsMatching(anyLong(), anyString())).thenReturn(true);

        var food = interpreter.interpret("hrana za mačke (granule) 2 kg");

        assertThat(food.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(food.requiredBrand()).isNull();
        assertThat(food.normalizedCategory()).isEqualTo("hrana za macke");
        assertThat(food.category()).contains("granule");
        assertThat(food.targetQuantity()).isEqualByComparingTo("2000");
    }

    @Test
    void aBrandInBracketsThatOnlyItsOwnProductsSayStaysTheBrand() {
        kind("kafa (Grand)", "kafa", false, "g");
        when(resolver.isKnownBrand("Grand")).thenReturn(true);
        when(resolver.kindHasProductsOfBrand(anyLong(), eq("Grand"))).thenReturn(true);
        when(resolver.wordsDescribeTheKind(7L, "Grand")).thenReturn(false);

        var coffee = interpreter.interpret("kafa (Grand)");

        assertThat(coffee.matchingRule()).isEqualTo(ShoppingItemRule.FLEXIBLE_CATEGORY);
        assertThat(coffee.category()).isEqualTo("kafa");
        assertThat(coffee.requiredBrand()).isEqualTo("Grand");
    }

    @Test
    void aBrandWithoutBracketsIsNotAskedWhetherItDescribesTheKind() {
        kind("Pivo Zaječarsko", "pivo", false, "ml");
        when(resolver.isKnownBrand("Zaječarsko")).thenReturn(true);
        when(resolver.kindHasProductsOfBrand(anyLong(), eq("Zaječarsko"))).thenReturn(true);
        when(resolver.wordsDescribeTheKind(anyLong(), anyString())).thenReturn(true);

        assertThat(interpreter.interpret("Pivo Zaječarsko").requiredBrand()).isEqualTo("Zaječarsko");
    }
}
