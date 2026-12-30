package com.overdrive.app.weather;

import java.io.IOException;

import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONObject;

/** A bounded weather reply with failure reasons that never include the request URL or response text. */
final class WeatherReply {
    private WeatherReply() {}

    private static final class Rejected extends IOException {
        Rejected(String reason) {
            super(reason);
        }
    }

    static JSONObject read(Response response, long maxBytes) throws Exception {
        if (!response.isSuccessful()) {
            throw new Rejected("HTTP " + response.code());
        }
        ResponseBody body = response.body();
        if (body == null) {
            throw new Rejected("missing response body");
        }
        // Check the stream too: chunked and transparently decompressed bodies can have no length.
        if (body.contentLength() > maxBytes || body.source().request(maxBytes + 1L)) {
            throw new Rejected("oversized response body");
        }
        return new JSONObject(body.string());
    }

    static String failureReason(Exception error) {
        // Other exception messages can contain coordinates, URLs or provider response text.
        return error instanceof Rejected ? error.getMessage() : error.getClass().getSimpleName();
    }
}
