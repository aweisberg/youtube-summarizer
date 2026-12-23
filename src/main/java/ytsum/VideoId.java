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

import java.net.URI;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A YouTube video id: exactly eleven characters of {@code A-Z a-z 0-9 _ -}. Everything that names a video
 * on disk, to yt-dlp or in a page is one of these, so nothing a user or YouTube sends reaches a path or a
 * command line in any other shape.
 */
public final class VideoId {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    private VideoId() {}

    public static boolean valid(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /** The id in what a user pasted: a bare id, or a watch, youtu.be, shorts, live or embed address. */
    public static Optional<String> parse(String pasted) {
        if (pasted == null) {
            return Optional.empty();
        }
        String text = pasted.strip();
        if (valid(text)) {
            return Optional.of(text);
        }
        if (text.length() > 2000) {
            return Optional.empty();
        }
        try {
            URI uri = URI.create(text.contains("://") ? text : "https://" + text);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            String path = uri.getPath() == null ? "" : uri.getPath();
            String id = null;
            if (host.equals("youtu.be")) {
                id = firstSegment(path, "/");
            } else if (host.equals("youtube.com") || host.endsWith(".youtube.com")
                    || host.equals("www.youtube-nocookie.com")) {
                if (path.equals("/watch")) {
                    id = queryValue(uri.getRawQuery(), "v");
                } else {
                    for (String prefix : new String[] {"/shorts/", "/live/", "/embed/", "/v/"}) {
                        if (path.startsWith(prefix)) {
                            id = firstSegment(path, prefix);
                        }
                    }
                }
            }
            return valid(id) ? Optional.of(id) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static String firstSegment(String path, String prefix) {
        String rest = path.substring(prefix.length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    private static String queryValue(String query, String name) {
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            if (pair.startsWith(name + "=")) {
                return pair.substring(name.length() + 1);
            }
        }
        return null;
    }
}
