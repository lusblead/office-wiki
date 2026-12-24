package wiki.http.web;

import org.springframework.http.HttpHeaders;
import wiki.http.application.port.SharedWikiS2Port.ResponseMetadata;

final class ResponseHeaders {
    private ResponseHeaders() { }
    static HttpHeaders from(ResponseMetadata metadata) {
        HttpHeaders headers = new HttpHeaders();
        if (metadata == null) return headers;
        if (metadata.etag() != null) {
            String etag = metadata.etag();
            if (!etag.startsWith("\"") && !etag.startsWith("W/\"")) etag = "\"" + etag + "\"";
            headers.setETag(etag);
        }
        if (metadata.snapshotId() != null) headers.set("X-Wiki-Snapshot-Id", metadata.snapshotId());
        if (metadata.commitSeq() != null) headers.set("X-Wiki-Commit-Seq", Long.toString(metadata.commitSeq()));
        if (metadata.policyRevision() != null) headers.set("X-Wiki-Policy-Revision", Long.toString(metadata.policyRevision()));
        if (metadata.indexRevision() != null) headers.set("X-Wiki-Index-Revision", Long.toString(metadata.indexRevision()));
        return headers;
    }
}
