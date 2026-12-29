import fetchMock from "fetch-mock";

import { setupBasename } from "__support__/basename";
import { api } from "metabase/api/client";

import {
  aiStreamingQuery,
  findMatchingInflightAiStreamingRequests,
} from "./requests";
import type { SSEEvent } from "./sse-types";
import { mockEndpoint, mockStreamedEndpoint } from "./test-utils";

const endpoint = "/some-streamed-endpoint";
const fakeBasename = "http://example.com";

describe("ai requests", () => {
  setupBasename(fakeBasename);

  describe("aiStreamingQuery", () => {
    afterEach(() => api.removeAllListeners(401));

    it("should call a request with a baseurl", async () => {
      const fetchSpy = jest.spyOn(global, "fetch");

      mockStreamedEndpoint(endpoint, {
        events: whoIsYourFavoriteResponse,
      });

      await aiStreamingQuery({ url: endpoint, body: {} });

      // The client wraps the args in a `Request`, so assert on its URL.
      const [request] = fetchSpy.mock.calls[0];
      // Unjustified type cast. FIXME
      expect((request as Request).url).toBe(
        "http://example.com/some-streamed-endpoint",
      );

      fetchSpy.mockRestore();
    });

    it("should return full result of a successful request", async () => {
      mockStreamedEndpoint(endpoint, {
        events: whoIsYourFavoriteResponse,
      });
      const result = await aiStreamingQuery({ url: endpoint, body: {} });
      expect(result).toMatchSnapshot();
    });

    it("should call callbacks for relevant chunk types", async () => {
      mockStreamedEndpoint(endpoint, {
        events: [
          { type: "text-start", id: "t1" },
          { type: "text-delta", id: "t1", delta: "Testing" },
          { type: "text-end", id: "t1" },
          { type: "data-state", data: {} },
          {
            type: "tool-input-available",
            toolCallId: "x",
            toolName: "x",
            input: {},
          },
          { type: "tool-output-available", toolCallId: "x", output: "" },
        ],
      });

      const successCbs = {
        onTextPart: jest.fn(),
        onDataPart: jest.fn(),
        onToolInputAvailable: jest.fn(),
        onToolResultPart: jest.fn(),
        onError: jest.fn(),
      };

      await aiStreamingQuery({ url: endpoint, body: {} }, successCbs);
      expect(successCbs.onTextPart).toHaveBeenCalled();
      expect(successCbs.onDataPart).toHaveBeenCalled();
      expect(successCbs.onToolInputAvailable).toHaveBeenCalled();
      expect(successCbs.onToolResultPart).toHaveBeenCalled();
      expect(successCbs.onError).not.toHaveBeenCalled();

      mockStreamedEndpoint(endpoint, {
        events: [{ type: "error", errorText: "boom" }],
      });

      const failureCbs = {
        onError: jest.fn(),
      };
      await aiStreamingQuery({ url: endpoint, body: {} }, failureCbs);
      expect(failureCbs.onError).toHaveBeenCalled();
    });

    it("throw error if bad http status code", async () => {
      const on401 = jest.fn();
      api.on(401, on401);
      fetchMock.post(`path:${endpoint}`, 500);
      await expect(
        aiStreamingQuery({ url: endpoint, body: {} }),
      ).rejects.toMatchObject({ status: 500 });
      expect(on401).not.toHaveBeenCalled();
    });

    it("preserves structured JSON error responses", async () => {
      fetchMock.post(`path:${endpoint}`, {
        status: 402,
        body: {
          message: "You've used all of your included AI service tokens.",
          "error-code": "metabase_ai_managed_locked",
        },
      });

      await expect(
        aiStreamingQuery({ url: endpoint, body: {} }),
      ).rejects.toMatchObject({
        status: 402,
        data: {
          message: "You've used all of your included AI service tokens.",
          "error-code": "metabase_ai_managed_locked",
        },
      });
    });

    it("emits 401 so the global handler can send the user to login", async () => {
      const on401 = jest.fn();
      api.on(401, on401);
      fetchMock.post(`path:${endpoint}`, 401);

      await expect(
        aiStreamingQuery({ url: endpoint, body: {} }),
      ).rejects.toMatchObject({ status: 401 });
      expect(on401).toHaveBeenCalledWith(endpoint);
    });

    it("throw error if no response", async () => {
      mockEndpoint(endpoint, async () => new Response(null, { status: 202 }));
      await expect(
        aiStreamingQuery({ url: endpoint, body: {} }),
      ).rejects.toThrow(/No response/);
    });

    it("should be able abort request via a passed in signal", async () => {
      const controller = new AbortController();

      fetchMock.post(`path:${endpoint}`, { delay: 100, status: 200 });
      const promise = aiStreamingQuery({
        url: endpoint,
        body: {},
        signal: controller.signal,
      });
      controller.abort();
      await expect(promise).rejects.toThrow(/The operation was aborted./);
    });

    it("delivers no event after an abort, even from a response that has arrived", async () => {
      const controller = new AbortController();
      const onDataPart = jest.fn();
      const events: SSEEvent[] = [
        { type: "text-delta", id: "t1", delta: "one two " },
        {
          type: "data-code_edit",
          data: { buffer_id: "qb", mode: "rewrite", value: "SELECT 1" },
        },
      ];
      // one chunk, so the client has all the events when it handles the first
      const chunk = events
        .map((event) => `data: ${JSON.stringify(event)}\n\n`)
        .join("");
      mockStreamedEndpoint(endpoint, { textChunks: [chunk] });

      const result = await aiStreamingQuery(
        { url: endpoint, body: {}, signal: controller.signal },
        { onTextPart: () => controller.abort(), onDataPart },
      );

      expect(onDataPart).not.toHaveBeenCalled();
      expect(result.aborted).toBe(true);
    });

    it("rejects when the request is aborted before the mock gets it", async () => {
      const controller = new AbortController();
      mockStreamedEndpoint(endpoint, {
        events: whoIsYourFavoriteResponse,
        waitForResponse: true,
      });

      const promise = aiStreamingQuery({
        url: endpoint,
        body: {},
        signal: controller.signal,
      });
      controller.abort();

      await expect(promise).rejects.toMatchObject({ name: "AbortError" });
    });

    describe("in-flight request tracking", () => {
      it("should register/unregister with inflight requests on a successful request", async () => {
        mockStreamedEndpoint(endpoint, {
          events: whoIsYourFavoriteResponse,
        });
        expect(findMatchingInflightAiStreamingRequests(endpoint).length).toBe(
          0,
        );
        const promise = aiStreamingQuery({ url: endpoint, body: {} });
        expect(findMatchingInflightAiStreamingRequests(endpoint).length).toBe(
          1,
        );
        await promise;
        expect(findMatchingInflightAiStreamingRequests(endpoint).length).toBe(
          0,
        );
      });

      it("should properly unregister with inflight requests on abort", async () => {
        const controller = new AbortController();

        fetchMock.post(`path:${endpoint}`, { delay: 100, status: 200 });
        expect(findMatchingInflightAiStreamingRequests(endpoint).length).toBe(
          0,
        );
        const promise = aiStreamingQuery({
          url: endpoint,
          body: {},
          signal: controller.signal,
        });
        expect(findMatchingInflightAiStreamingRequests(endpoint).length).toBe(
          1,
        );
        controller.abort();
        expect(findMatchingInflightAiStreamingRequests(endpoint).length).toBe(
          0,
        );
        try {
          await promise;
        } catch (err) {}
      });
    });
  });
});

const whoIsYourFavoriteResponse: SSEEvent[] = [
  { type: "text-start", id: "t1" },
  { type: "text-delta", id: "t1", delta: "You, but don't tell anyone." },
  { type: "text-end", id: "t1" },
  { type: "data-state", data: { queries: {} } },
];
