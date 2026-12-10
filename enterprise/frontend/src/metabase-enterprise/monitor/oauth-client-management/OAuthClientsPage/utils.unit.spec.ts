import { PAGE_SIZE } from "metabase/monitor/constants";

import type { OAuthClientsUrlState } from "./types";
import { buildListParams, urlStateConfig } from "./utils";

const DEFAULT_STATE: OAuthClientsUrlState = {
  page: 0,
  query: "",
  tab: "active",
  sort_column: "created_at",
  sort_direction: "desc",
};

describe("OAuthClientsPage/utils", () => {
  describe("urlStateConfig.parse", () => {
    it("returns defaults for an empty query", () => {
      expect(urlStateConfig.parse({})).toEqual(DEFAULT_STATE);
    });

    it("parses the tab, falling back to Active", () => {
      expect(urlStateConfig.parse({ tab: "revoked" }).tab).toBe("revoked");
      expect(urlStateConfig.parse({ tab: "active" }).tab).toBe("active");
      expect(urlStateConfig.parse({ tab: "garbage" }).tab).toBe("active");
    });

    it("parses the sort, falling back to newest registration first", () => {
      expect(
        urlStateConfig.parse({
          sort_column: "live_access_tokens",
          sort_direction: "asc",
        }),
      ).toMatchObject({
        sort_column: "live_access_tokens",
        sort_direction: "asc",
      });
      expect(
        urlStateConfig.parse({
          sort_column: "client_secret_hash",
          sort_direction: "sideways",
        }),
      ).toMatchObject({ sort_column: "created_at", sort_direction: "desc" });
    });
  });

  describe("urlStateConfig.serialize", () => {
    it("omits every param at its default, so a pristine page has a clean URL", () => {
      expect(urlStateConfig.serialize(DEFAULT_STATE)).toEqual({
        page: undefined,
        query: undefined,
        tab: undefined,
        sort_column: undefined,
        sort_direction: undefined,
      });
    });

    it("writes each param that differs from the default", () => {
      expect(
        urlStateConfig.serialize({
          page: 2,
          query: "claude",
          tab: "revoked",
          sort_column: "user_count",
          sort_direction: "asc",
        }),
      ).toEqual({
        page: "2",
        query: "claude",
        tab: "revoked",
        sort_column: "user_count",
        sort_direction: "asc",
      });
    });

    it("round-trips a populated state", () => {
      const state: OAuthClientsUrlState = {
        page: 4,
        query: "reporting bot",
        tab: "revoked",
        sort_column: "client_name",
        sort_direction: "asc",
      };
      expect(urlStateConfig.parse(urlStateConfig.serialize(state))).toEqual(
        state,
      );
    });
  });

  describe("buildListParams", () => {
    it("asks for the active clients on the first page, newest first", () => {
      expect(buildListParams(DEFAULT_STATE, PAGE_SIZE)).toEqual({
        limit: PAGE_SIZE,
        offset: 0,
        status: "active",
        query: undefined,
        "sort-column": "created_at",
        "sort-direction": "desc",
      });
    });

    it("asks for the revoked clients, offset by the page", () => {
      expect(
        buildListParams(
          { ...DEFAULT_STATE, page: 2, tab: "revoked" },
          PAGE_SIZE,
        ),
      ).toMatchObject({ status: "revoked", offset: 2 * PAGE_SIZE });
    });

    it("sends the search as the endpoint's filter", () => {
      expect(
        buildListParams({ ...DEFAULT_STATE, query: "claude" }, PAGE_SIZE),
      ).toMatchObject({ query: "claude" });
    });

    it("omits a blank search, which the endpoint rejects", () => {
      expect(
        buildListParams({ ...DEFAULT_STATE, query: "" }, PAGE_SIZE),
      ).toMatchObject({ query: undefined });
    });

    it("sends the sort the headers put in the URL", () => {
      expect(
        buildListParams(
          {
            ...DEFAULT_STATE,
            sort_column: "live_access_tokens",
            sort_direction: "asc",
          },
          PAGE_SIZE,
        ),
      ).toMatchObject({
        "sort-column": "live_access_tokens",
        "sort-direction": "asc",
      });
    });
  });
});
