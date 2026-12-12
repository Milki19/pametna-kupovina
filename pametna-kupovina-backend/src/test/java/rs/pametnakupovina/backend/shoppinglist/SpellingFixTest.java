package rs.pametnakupovina.backend.shoppinglist;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SpellingFixTest {

    private final Set<String> kinds = Set.of("mleko", "jogurt", "secer", "kafa", "kasa", "pavlaka", "so");

    @Test
    void aLetterMissingAddedChangedOrSwappedIsTheKind() {
        assertThat(SpellingFix.fix("mlko", kinds)).contains("mleko");
        assertThat(SpellingFix.fix("jogrut", kinds)).contains("jogurt");
        assertThat(SpellingFix.fix("Jogurtt 2", kinds)).contains("jogurt 2");
        assertThat(SpellingFix.fix("pavlka 20%", kinds)).contains("pavlaka 20%");
        assertThat(SpellingFix.fix("šećr", kinds)).contains("secer");
    }

    @Test
    void onlyOneCloseWordLongEnoughWithTheSameFirstLetter() {
        // "kava" is one letter off both "kafa" and "kasa".
        assertThat(SpellingFix.fix("kava", kinds)).isEmpty();
        assertThat(SpellingFix.fix("sok", kinds)).isEmpty();
        assertThat(SpellingFix.fix("aleko", kinds)).isEmpty();
        assertThat(SpellingFix.fix("mleko", kinds)).isEmpty();
        assertThat(SpellingFix.fix("tortilje", kinds)).isEmpty();
    }

    @Test
    void ofTwoCloseWordsTheOneOfTheSameStem() {
        // "mesa" is one letter off "meso" and "meda", but a form of "meso".
        Set<String> meatAndHoney = Set.of("meso", "meda", "med");
        assertThat(SpellingFix.fix("mlevenog mesa", meatAndHoney)).contains("mlevenog meso");
        assertThat(SpellingFix.fix("meda", meatAndHoney)).isEmpty();
    }

    @Test
    void oneEdit() {
        assertThat(SpellingFix.oneEditApart("mleko", "mlkeo")).isTrue();
        assertThat(SpellingFix.oneEditApart("mleko", "mleka")).isTrue();
        assertThat(SpellingFix.oneEditApart("mleko", "mlekoo")).isTrue();
        assertThat(SpellingFix.oneEditApart("mleko", "melko")).isTrue();
        assertThat(SpellingFix.oneEditApart("mleko", "malko")).isFalse();
        assertThat(SpellingFix.oneEditApart("mleko", "mleko")).isFalse();
    }
}
