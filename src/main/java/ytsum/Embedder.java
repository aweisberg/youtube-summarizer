/*
 * Copyright 2026 Ariel Weisberg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ytsum;

/**
 * Turns text into a vector whose direction says what the text is about: two texts on the same matter
 * point nearly the same way, whatever their words. Every vector has length one, so the likeness of two
 * of them is their dot product.
 */
public interface Embedder {
    /** Names the model. Vectors are kept under this name, so those of another model are made again. */
    String name();

    /** The vector of a passage that may be searched for. */
    float[] passage(String text);

    /** The vector of what someone is searching for. */
    float[] query(String text);

    /**
     * The likeness below which a passage has nothing to do with a query: about the most this model finds
     * between unrelated texts. It only keeps out the plainly unrelated; which passages answer a search is
     * decided among those above it.
     */
    float least();
}
