package az.urlshortener.dto.response;

import java.util.List;

/** @param nextCursor pass as {@code cursor} to get the next page; null on the last page */
public record CursorPage<T>(List<T> items, String nextCursor) {
}
