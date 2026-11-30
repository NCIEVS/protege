package org.protege.editor.core.plugin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * An optional allow-list of extension unique identifiers ({@code <bundle>.<id>}), read from the file
 * named by the {@value #ALLOW_LIST_PROPERTY} system property. When configured, only listed extensions
 * load, so a stripped-down application (e.g. the standalone server-administration app) can be built
 * from the same Protégé distribution. An entry ending in {@code .*} allows every extension of that
 * bundle; blank lines and {@code #} comments are ignored. Without the property everything loads.
 */
public final class ExtensionAllowList {

    public static final String ALLOW_LIST_PROPERTY = "protege.extensions.allow";

    private static final Logger logger = LoggerFactory.getLogger(ExtensionAllowList.class);

    private static final ExtensionAllowList INSTANCE = load(System.getProperty(ALLOW_LIST_PROPERTY));

    private final boolean active;

    private final Set<String> ids;

    private final List<String> prefixes;

    private ExtensionAllowList(boolean active, Set<String> ids, List<String> prefixes) {
        this.active = active;
        this.ids = ids;
        this.prefixes = prefixes;
    }

    public static ExtensionAllowList getInstance() {
        return INSTANCE;
    }

    /** True when an allow-list is in effect, i.e. Protégé is running as a restricted application. */
    public boolean isActive() {
        return active;
    }

    public boolean isAllowed(String uniqueId) {
        if (!active) {
            return true;
        }
        if (uniqueId == null) {
            return false;
        }
        if (ids.contains(uniqueId)) {
            return true;
        }
        for (String prefix : prefixes) {
            if (uniqueId.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    static ExtensionAllowList load(String file) {
        if (file == null || file.trim().isEmpty()) {
            return new ExtensionAllowList(false, Collections.emptySet(), Collections.emptyList());
        }
        Set<String> ids = new HashSet<>();
        List<String> prefixes = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(Paths.get(file.trim()), StandardCharsets.UTF_8)) {
                String entry = line.trim();
                if (entry.isEmpty() || entry.startsWith("#")) {
                    continue;
                }
                if (entry.endsWith(".*")) {
                    prefixes.add(entry.substring(0, entry.length() - 1));
                }
                else {
                    ids.add(entry);
                }
            }
        }
        catch (IOException e) {
            // Fail closed: a configured but unreadable list must not silently expose the full editor.
            logger.error("Could not read extension allow-list {}; loading no extensions", file, e);
            return new ExtensionAllowList(true, Collections.emptySet(), Collections.emptyList());
        }
        logger.info("Extension allow-list {} in effect: {} ids, {} bundle prefixes", file, ids.size(), prefixes.size());
        return new ExtensionAllowList(true, ids, prefixes);
    }
}
