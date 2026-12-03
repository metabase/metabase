import fetchMock from "fetch-mock";

import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { Comment } from "metabase-types/api";
import { createMockComment } from "metabase-types/api/mocks/comment";
import { createMockDocumentContent } from "metabase-types/api/mocks/document";

import { Comments } from "./Comments";

const FIRST_DOCUMENT = { target_id: 1, target_type: "document" } as const;
const SECOND_DOCUMENT = { target_id: 2, target_type: "document" } as const;

function makeComment(targetId: number, text: string, resolved: boolean) {
  return createMockComment({
    target_id: targetId,
    is_resolved: resolved,
    content: createMockDocumentContent({
      content: [{ type: "paragraph", content: [{ type: "text", text }] }],
    }),
  });
}

function commentUrl() {
  return "/document";
}

it("does not display the previous document's threads while the next document loads", async () => {
  const secondResponse = defer<{ comments: Comment[] }>();
  const endpoint = "path:/api/comment";
  const firstComment = makeComment(1, "First document thread", true);
  fetchMock.get(endpoint, (call) =>
    new URL(call.url).searchParams.get("target_id") === "1"
      ? { comments: [firstComment] }
      : secondResponse.promise,
  );
  const { rerender } = renderWithProviders(
    <Comments
      commentTarget={FIRST_DOCUMENT}
      childTargetId="all"
      useCommentUrl={commentUrl}
    />,
  );
  expect(
    await screen.findByRole("tab", { name: "Resolved (1)" }),
  ).toBeInTheDocument();

  try {
    rerender(
      <Comments
        commentTarget={SECOND_DOCUMENT}
        childTargetId="all"
        useCommentUrl={commentUrl}
      />,
    );
    await waitFor(() => {
      expect(
        fetchMock.callHistory
          .calls(endpoint)
          .map((call) => new URL(call.url).searchParams.get("target_id")),
      ).toEqual(["1", "2"]);
    });
    expect(
      screen.queryByRole("tab", { name: "Resolved (1)" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("First document thread")).not.toBeInTheDocument();
  } finally {
    secondResponse.resolve({
      comments: [makeComment(2, "Second document reply", false)],
    });
  }
  expect(await screen.findByText("Second document reply")).toBeInTheDocument();
});
