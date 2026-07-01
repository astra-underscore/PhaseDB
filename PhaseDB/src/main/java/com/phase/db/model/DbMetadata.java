package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.*;

/**
 * Root metadata object stored at the end of the .db file as JSON.
 *
 * Clojure equivalent:
 *   {:files    {file-name {item-id [revision ...]}}
 *    :cas      {sha256-hash {:offset N :length N}}
 *    :blob-meta {sha256-hash {:filenames [...] ...}}
 *    :tx-id    N}
 *
 * NOTE: The Java format uses JSON rather than EDN.  The file magic is
 * "PHASEDB\u0002" (byte 2) to distinguish it from Clojure EDN databases
 * ("PHASEDB\u0001").  Existing Clojure databases cannot be read directly;
 * see MIGRATION.md for conversion instructions.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DbMetadata {
    /** files → itemId → ordered list of revisions (oldest first). */
    public Map<String, Map<String, List<Revision>>> files    = new LinkedHashMap<>();
    /** sha256 hash → byte location inside the file. */
    public Map<String, BlobInfo>                    cas      = new LinkedHashMap<>();
    /** sha256 hash → user-visible blob metadata. */
    public Map<String, BlobMeta>                    blobMeta = new LinkedHashMap<>();
    public long                                     txId     = 0;

    public DbMetadata() {}

    public static DbMetadata empty() { return new DbMetadata(); }
}
