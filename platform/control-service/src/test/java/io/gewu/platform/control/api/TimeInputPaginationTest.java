package io.gewu.platform.control.api;

import io.gewu.platform.control.domain.RunStartException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

class TimeInputPaginationTest {
  private static final String BEARER = "Bearer " + "a".repeat(32);

  @Test void onlyTheTimeSourcePagesAcceptExplicitSingleValuedCursors() {
    var request = request("after=257&limit=1");
    assertEquals(new RunStartController.PagedCaller(BEARER, 257, 1), RunStartController.pagedCaller("space", request));
    assertEquals(new RunStartController.PagedCaller(BEARER, 0, 16),
        RunStartController.pagedCaller("space", request(null)));
    assertEquals("INVALID_START_REQUEST",
        assertThrows(RunStartException.class, () -> RunStartController.caller("space", request)).code());
    for (String invalid : new String[]{"after=1&after=2", "limit=1&limit=2", "other=1", "after=-1",
        "after=9223372036854775808", "limit=2147483648", "after=2&", "after=%32"}) {
      assertEquals("INVALID_START_REQUEST",
          assertThrows(RunStartException.class, () -> RunStartController.pagedCaller("space", request(invalid))).code(),
          invalid);
    }
  }

  private static MockHttpServletRequest request(String query) {
    var request = new MockHttpServletRequest("GET", "/time-input/lanes/l/segments");
    request.setQueryString(query);
    request.addHeader("Authorization", BEARER);
    return request;
  }
}
