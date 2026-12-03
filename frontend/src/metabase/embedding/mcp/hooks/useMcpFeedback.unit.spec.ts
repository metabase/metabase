import { act } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { renderHookWithProviders, waitFor } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { useMcpFeedback } from "./useMcpFeedback";

describe("useMcpFeedback", () => {
  it("submits the MCP feedback payload", async () => {
    fetchMock.post("path:/api/embed-mcp/feedback", 200);
    const { result } = renderHookWithProviders(
      () =>
        useMcpFeedback({
          instanceUrl: "https://metabase.example",
          mcpSessionId: "mcp-session-id",
          prompt: "visualize customers",
          query: "encoded-query",
          uiCredential: "ui-credential",
        }),
      {},
    );

    act(() => {
      result.current.setSelectedFeedback("negative");
    });

    await act(async () => {
      await result.current.handleFeedbackSubmit({
        issue_type: "wrong-visualization",
        freeform_feedback: "Needs a different chart",
      });
    });

    await waitFor(() => {
      expect(fetchMock.callHistory.called("path:/api/embed-mcp/feedback")).toBe(
        true,
      );
    });

    const lastCall = fetchMock.callHistory.lastCall(
      "path:/api/embed-mcp/feedback",
      { method: "POST" },
    );

    // Unjustified type cast. FIXME
    expect(JSON.parse(lastCall?.options?.body as string)).toEqual({
      feedback: {
        positive: false,
        issue_type: "wrong-visualization",
        freeform_feedback: "Needs a different chart",
      },
      conversation_data: {
        source: "mcp",
        prompt: "visualize customers",
        query: "encoded-query",
      },
    });
  });

  it("does not replace a new feedback choice after returning to the same query", async () => {
    const pendingResponse = defer<number>();
    fetchMock.post(
      "path:/api/embed-mcp/feedback",
      () => pendingResponse.promise,
    );
    const { result, rerender } = renderHookWithProviders(
      ({ query }) =>
        useMcpFeedback({
          instanceUrl: "https://metabase.example",
          mcpSessionId: "mcp-session-id",
          prompt: "visualize customers",
          query,
          uiCredential: "ui-credential",
        }),
      { initialProps: { query: "first-query" } },
    );

    act(() => result.current.setSelectedFeedback("negative"));
    let submission: Promise<void> | undefined;
    act(() => {
      submission = result.current.handleFeedbackSubmit({
        issue_type: "wrong-visualization",
        freeform_feedback: "Needs a different chart",
      });
    });
    expect(result.current.isSubmittingFeedback).toBe(true);

    rerender({ query: "second-query" });
    rerender({ query: "first-query" });
    act(() => result.current.setSelectedFeedback("positive"));
    await act(async () => {
      pendingResponse.resolve(200);
      await submission;
    });

    expect(result.current.selectedFeedback).toBe("positive");
    expect(result.current.submittedFeedback).toBeNull();
    expect(result.current.isSubmittingFeedback).toBe(false);
  });
});
