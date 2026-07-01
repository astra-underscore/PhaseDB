package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

/**
 * User-visible metadata for a CAS blob.
 * Clojure equivalent: {:filenames [...] :uploaders [...] :content-type "..." :size N
 *                      :note "..." :first-seen "iso" :last-seen "iso"}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class BlobMeta {
    public List<String> filenames   = new ArrayList<>();
    public List<String> uploaders   = new ArrayList<>();
    public String       contentType;
    public Long         size;
    public String       note        = "";
    public String       firstSeen;
    public String       lastSeen;

    public BlobMeta() {}

    /** Add a filename if not already present (mirrors Clojure add-uniq). */
    public void addFilename(String name) {
        if (name != null && !filenames.contains(name)) filenames.add(name);
    }
    public void addUploader(String u) {
        if (u != null && !uploaders.contains(u)) uploaders.add(u);
    }
}
