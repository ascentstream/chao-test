/**
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.ascentsream.tests.kop.common;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The committed-versus-received comparison behind the exactly-once verdicts of the newer lanes:
 * a cold-restart replay, a consume-process-produce chain, interleaved producers on one
 * partition. They all assert the same thing - what was committed arrives, exactly as often as
 * it was committed, and nothing else does - so the comparison is one shared function.
 *
 * <p>An aborted batch resurfacing shows up as foreign; a committed record lost by a restart
 * shows up as missing; a record delivered twice as duplicated. Values that the harness itself
 * committed twice (it does not, but the comparison stays honest about it) must arrive twice.
 */
public final class SetCheck {

    private SetCheck() {
    }

    /** What the comparison found, each entry "topic/value"; ok() is the verdict. */
    public interface Outcome {
        /** committed values that did not arrive (or arrived less often than committed). */
        List<String> missing();

        /** values that arrived more often than they were committed or left of unknown outcome. */
        List<String> duplicated();

        /** values that were never committed at all - among them any resurfaced abort. */
        List<String> foreign();

        boolean ok();
    }

    /**
     * Compares topic -&gt; value -&gt; count maps, the shape the harness CSV readers build.
     * The findings are sorted, so equal evidence yields equal reports.
     */
    public static Outcome compare(Map<String, Map<Integer, Long>> committed,
                                  Map<String, Map<Integer, Long>> received) {
        return compare(committed, received, java.util.Collections.emptyMap());
    }

    /**
     * Same comparison, with the copies whose transaction outcome stayed unknown (a commit
     * that timed out may have committed or aborted broker-side): seeing such a copy is
     * correct, not seeing it is correct. Each of them may arrive once beside the committed
     * copies of its value: fewer than the committed copies is missing, more than committed
     * plus unknown is duplicated.
     */
    public static Outcome compare(Map<String, Map<Integer, Long>> committed,
                                  Map<String, Map<Integer, Long>> received,
                                  Map<String, Map<Integer, Long>> unknown) {
        List<String> missing = new ArrayList<>();
        List<String> duplicated = new ArrayList<>();
        List<String> foreign = new ArrayList<>();

        Map<String, Map<Integer, Long>> committedSorted = sorted(committed);
        Map<String, Map<Integer, Long>> receivedSorted = sorted(received);
        Map<String, Map<Integer, Long>> unknownSorted = sorted(unknown);
        for (Map.Entry<String, Map<Integer, Long>> entry : committedSorted.entrySet()) {
            String topic = entry.getKey();
            Map<Integer, Long> got = receivedSorted.getOrDefault(topic, java.util.Collections.emptyMap());
            Map<Integer, Long> unknownValues = unknownSorted.getOrDefault(topic, java.util.Collections.emptyMap());
            for (Map.Entry<Integer, Long> value : entry.getValue().entrySet()) {
                long expected = value.getValue();
                long actual = got.getOrDefault(value.getKey(), 0L);
                // each copy of unknown outcome may arrive once beside the committed copies
                long tolerated = unknownValues.getOrDefault(value.getKey(), 0L);
                if (actual < expected) {
                    missing.add(actual == 0
                            ? topic + "/" + value.getKey()
                            : topic + "/" + value.getKey() + " (" + actual + " of " + expected + ")");
                } else if (actual > expected + tolerated) {
                    duplicated.add(topic + "/" + value.getKey() + " x" + actual);
                }
            }
        }
        for (Map.Entry<String, Map<Integer, Long>> entry : receivedSorted.entrySet()) {
            String topic = entry.getKey();
            Map<Integer, Long> wanted = committedSorted.getOrDefault(topic, java.util.Collections.emptyMap());
            Map<Integer, Long> unknownValues = unknownSorted.getOrDefault(topic, java.util.Collections.emptyMap());
            for (Map.Entry<Integer, Long> value : entry.getValue().entrySet()) {
                if (!wanted.containsKey(value.getKey()) && !unknownValues.containsKey(value.getKey())) {
                    foreign.add(topic + "/" + value.getKey());
                }
            }
        }

        List<String> missingFinal = List.copyOf(missing);
        List<String> duplicatedFinal = List.copyOf(duplicated);
        List<String> foreignFinal = List.copyOf(foreign);
        return new Outcome() {
            @Override
            public List<String> missing() {
                return missingFinal;
            }

            @Override
            public List<String> duplicated() {
                return duplicatedFinal;
            }

            @Override
            public List<String> foreign() {
                return foreignFinal;
            }

            @Override
            public boolean ok() {
                return missingFinal.isEmpty() && duplicatedFinal.isEmpty() && foreignFinal.isEmpty();
            }
        };
    }

    private static Map<String, Map<Integer, Long>> sorted(Map<String, Map<Integer, Long>> counts) {
        Map<String, Map<Integer, Long>> tree = new TreeMap<>();
        counts.forEach((topic, values) -> tree.put(topic, new TreeMap<>(values)));
        return tree;
    }
}
