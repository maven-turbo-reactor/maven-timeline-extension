package com.github.seregamorph.maven.timeline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GoalsProgressTest {

    private static final GroupArtifactId A = new GroupArtifactId("g", "a");
    private static final GroupArtifactId B = new GroupArtifactId("g", "b");
    private static final GroupArtifactId C = new GroupArtifactId("g", "c");

    @Test
    public void shouldUseUpfrontPlanAndCorrectIt() {
        List<Integer> totals = new ArrayList<>();
        GoalsProgress progress = new GoalsProgress(totals::add);
        Map<GroupArtifactId, Integer> planned = new HashMap<>();
        planned.put(A, 5);
        planned.put(B, 3);
        progress.reset(Arrays.asList(A, B), planned);
        assertEquals(8, progress.total());

        // the actual plan differs from the upfront one (e.g. altered by an extension)
        progress.onLifecycleStart(A, 6);
        assertEquals(9, progress.total());
        // a forked lifecycle adds goals beyond the plan
        for (int i = 0; i < 7; i++) {
            progress.onGoal(A);
        }
        assertEquals(10, progress.total());
        progress.onComplete(A);
        assertEquals(10, progress.total());

        // a module may have been planned with more goals than it actually does
        progress.onLifecycleStart(B, 3);
        progress.onGoal(B);
        progress.onComplete(B);
        assertEquals(8, progress.total());

        assertEquals(Arrays.asList(8, 9, 10, 8), totals);
    }

    @Test
    public void shouldExtrapolateUnknownModules() {
        GoalsProgress progress = new GoalsProgress(total -> {
        });
        progress.reset(Arrays.asList(A, B, C), null);
        // nothing to estimate from
        assertEquals(-1, progress.total());

        progress.onLifecycleStart(A, 4);
        assertEquals(12, progress.total());
        progress.onLifecycleStart(B, 2);
        // known 4 + 2, the unknown module is expected to do the average
        assertEquals(9, progress.total());
    }

    @Test
    public void shouldCountModuleReenteredWithPartialPlans() {
        GoalsProgress progress = new GoalsProgress(total -> {
        });
        progress.reset(Collections.singletonList(A), Collections.singletonMap(A, 4));
        // main part
        progress.onLifecycleStart(A, 2);
        progress.onGoal(A);
        progress.onGoal(A);
        progress.onComplete(A);
        assertEquals(2, progress.total());
        // test part
        progress.onLifecycleStart(A, 2);
        assertEquals(4, progress.total());
        progress.onGoal(A);
        progress.onGoal(A);
        progress.onComplete(A);
        assertEquals(4, progress.total());
    }

    @Test
    public void shouldCountUnexpectedModule() {
        GoalsProgress progress = new GoalsProgress(total -> {
        });
        progress.reset(Collections.singletonList(A), Collections.singletonMap(A, 2));
        progress.onGoal(B);
        // its plan is unknown: expected to do the average (2) of the known modules
        assertEquals(4, progress.total());
        progress.onComplete(B);
        assertEquals(3, progress.total());
    }
}
