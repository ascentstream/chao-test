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

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where every received record was in the log, kept in arrival order. The counts behind a
 * verdict say that a value arrived twice; only the places say which records those were: the
 * same place twice is one record delivered twice, two places are two records in the log.
 */
public final class Arrivals {

    /** "topic/value" to where each copy arrived, in arrival order. */
    private final Map<String, List<String>> places = new HashMap<>();

    /** One record as the consumer handed it over. */
    public void add(String topic, int value, int partition, long offset, long timestamp) {
        places.computeIfAbsent(topic + "/" + value, __ -> new ArrayList<>())
                .add("partition " + partition + " offset " + offset + " at "
                        + Instant.ofEpochMilli(timestamp));
    }

    /**
     * Where every copy of the value of a finding arrived, in arrival order. A finding names its
     * value as "topic/value" and may go on with " x2" or " (1 of 2)".
     */
    public List<String> of(String finding) {
        int end = finding.indexOf(' ');
        return List.copyOf(places.getOrDefault(end < 0 ? finding : finding.substring(0, end),
                List.of()));
    }
}
