package org.example.backend.service;

import java.util.Locale;
import java.util.Set;

/** Canada's 13 province and territory codes, as the form sends them and migration V24 allows them. */
public final class Provinces {

    public static final Set<String> CODES = Set.of(
            "AB", "BC", "MB", "NB", "NL", "NS", "ON", "PE", "QC", "SK", "NT", "NU", "YT");

    /** The lists' filter value for "no province saved". */
    public static final String NONE = "NONE";

    private Provinces() {
    }

    /** The code in capitals, or null when it is not one of the 13. */
    public static String of(Object value) {
        if (value == null) return null;
        String code = value.toString().trim().toUpperCase(Locale.ROOT);
        return CODES.contains(code) ? code : null;
    }
}
