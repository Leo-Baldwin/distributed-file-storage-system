package com.leo.dfss.protocol;

/** Asks where new chunks should go. @param copies 0 for the default */
public record UploadTargetsRequest(int copies) {
}
