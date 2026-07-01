package com.phase.db.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Location of a blob's bytes inside the database file (stored in :cas map). */
@JsonIgnoreProperties(ignoreUnknown = true)
public class BlobInfo {
    public long offset;
    public int  length;

    public BlobInfo() {}
    public BlobInfo(long offset, int length) {
        this.offset = offset;
        this.length = length;
    }
}
