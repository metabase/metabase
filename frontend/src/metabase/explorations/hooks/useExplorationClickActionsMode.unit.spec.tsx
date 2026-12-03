import { act, render, renderHook } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {
  type ComponentType,
  Suspense,
  startTransition,
  useMemo,
  useState,
} from "react";

import { screen } from "__support__/ui";
import {
  trackExplorationCommentCreated,
  trackExplorationExploreFurtherClicked,
} from "metabase/explorations/analytics";
import type { ExplorationCommentEditor } from "metabase/explorations/components/ExplorationVisualization/ExplorationCommentEditor";
import { createQuery } from "metabase/explorations/test-utils";
import { defer } from "metabase/utils/promise";
import type {
  ClickActionPopoverProps,
  ClickObject,
} from "metabase/visualizations/types";
import { createMockColumn } from "metabase-types/api/mocks";
import { createMockDocumentContent } from "metabase-types/api/mocks/document";

import type { CommentDrafts } from "../types";

import { useExplorationClickActionsMode } from "./useExplorationClickActionsMode";

const defaultQuery = createQuery({
  id: 101,
  name: "q-101",
  status: "done",
  segment_name: null,
});
const defaultQueryIds = [101];
const defaultQueriesById = { 101: defaultQuery };

const exploreFurtherMock = jest.fn();
const createCommentMock = jest.fn();
const sendToastMock = jest.fn();

jest.mock("metabase/api/exploration", () => ({
  useExploreFurtherMutation: () => [exploreFurtherMock],
}));

jest.mock("metabase/api/comment", () => ({
  useCreateCommentMutation: () => [createCommentMock],
}));

jest.mock("metabase/common/hooks", () => ({
  ...jest.requireActual("metabase/common/hooks"),
  useToast: () => [sendToastMock],
}));

jest.mock("metabase/explorations/analytics", () => ({
  trackExplorationCommentCreated: jest.fn(),
  trackExplorationExploreFurtherClicked: jest.fn(),
}));

jest.mock(
  "../components/ExplorationVisualization/ExplorationCommentEditor",
  () => ({
    ExplorationCommentEditor: ({
      onAddComment,
      placeholder,
      commentDrafts,
      pageId,
    }: Parameters<typeof ExplorationCommentEditor>[0]) => (
      <div>
        {placeholder && <span>{placeholder}</span>}
        <span>{commentDrafts[pageId]?.content?.[0]?.content?.[0]?.text}</span>
        <button
          type="button"
          onClick={() => onAddComment(createMockDocumentContent())}
        >
          Submit comment
        </button>
      </div>
    ),
  }),
);

function makeClicked(overrides: Partial<ClickObject> = {}): ClickObject {
  return {
    value: 10,
    column: createMockColumn({ name: "count", source: "aggregation" }),
    dimensions: [
      {
        column: createMockColumn({
          name: "category",
          source: "breakout",
          field_ref: ["field", 1, null],
        }),
        value: "Gadget",
      },
    ],
    settings: {},
    cardId: 101,
    ...overrides,
  };
}

function getAddCommentPopover(
  actions: Array<{
    name: string;
    popover?: ComponentType<ClickActionPopoverProps>;
  }>,
) {
  return actions.find((item) => item.name === "add-comment")?.popover;
}

function renderMode(
  overrides: Partial<Parameters<typeof useExplorationClickActionsMode>[0]> = {},
) {
  const setCommentDrafts = jest.fn();
  const view = renderHook(
    ({ commentDrafts }) =>
      useExplorationClickActionsMode({
        explorationId: 42,
        pageId: 7,
        queryType: "default",
        commentDrafts,
        setCommentDrafts,
        seriesQueryIds: defaultQueryIds,
        queriesById: defaultQueriesById,
        ...overrides,
      }),
    {
      initialProps: {
        // Unjustified type cast. FIXME
        commentDrafts: {} as CommentDrafts,
      },
    },
  );
  return { ...view, setCommentDrafts };
}

describe("useExplorationClickActionsMode", () => {
  beforeEach(() => {
    exploreFurtherMock.mockReset();
    createCommentMock.mockReset();
    sendToastMock.mockReset();
    jest.mocked(trackExplorationExploreFurtherClicked).mockClear();
    jest.mocked(trackExplorationCommentCreated).mockClear();
    exploreFurtherMock.mockResolvedValue({ data: {} });
    createCommentMock.mockResolvedValue({ data: {} });
  });

  it("opens the comment editor with the committed draft while a preview is suspended", async () => {
    const pendingPreview = defer<void>();
    const createDraft = (text: string): CommentDrafts => ({
      "7": createMockDocumentContent({
        content: [{ type: "paragraph", content: [{ type: "text", text }] }],
      }),
    });
    const visibleDraft = createDraft("Visible draft");
    const previewDraft = createDraft("Preview draft");
    const setCommentDrafts = jest.fn<
      void,
      [React.SetStateAction<CommentDrafts>]
    >();

    function Preview(): never {
      throw pendingPreview.promise;
    }

    function Chart({
      mode,
    }: {
      mode: ReturnType<typeof useExplorationClickActionsMode>;
    }) {
      const [open, setOpen] = useState(false);
      const CommentPopover = useMemo(
        () => getAddCommentPopover(mode.actionsForClick(makeClicked())),
        [mode],
      );
      return (
        <>
          <button onClick={() => setOpen(true)}>Open comment</button>
          {open && CommentPopover && (
            <CommentPopover
              series={null}
              onClick={() => undefined}
              onChangeCardAndRun={() => undefined}
              onUpdateVisualizationSettings={() => undefined}
              onClose={() => setOpen(false)}
            />
          )}
        </>
      );
    }

    function ModeHost({ showPreview }: { showPreview: boolean }) {
      const mode = useExplorationClickActionsMode({
        explorationId: 42,
        pageId: 7,
        queryType: "default",
        commentDrafts: showPreview ? previewDraft : visibleDraft,
        setCommentDrafts,
        seriesQueryIds: defaultQueryIds,
        queriesById: defaultQueriesById,
      });
      return (
        <>
          <Chart mode={mode} />
          {showPreview && <Preview />}
        </>
      );
    }

    function Harness() {
      const [showPreview, setShowPreview] = useState(false);
      return (
        <>
          <button onClick={() => startTransition(() => setShowPreview(true))}>
            Preview draft revision
          </button>
          <Suspense fallback={<div>Preview loading</div>}>
            <ModeHost showPreview={showPreview} />
          </Suspense>
        </>
      );
    }

    render(<Harness />);
    await userEvent.click(
      screen.getByRole("button", { name: "Preview draft revision" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Open comment" }));
    expect(screen.getByText("Visible draft")).toBeVisible();
    expect(screen.queryByText("Preview draft")).not.toBeInTheDocument();
  });

  it("shows explore further before add comment for eligible clicks", () => {
    const { result } = renderMode();
    const actions = result.current.actionsForClick(makeClicked());

    expect(actions.map((action) => action.name)).toEqual([
      "explore-further",
      "add-comment",
    ]);
  });

  it("fires explore further with filters and closes the popover", async () => {
    const closePopover = jest.fn();
    const { result } = renderMode();
    // Unjustified type cast. FIXME
    const exploreAction = result.current
      .actionsForClick(makeClicked())
      .find((action) => action.name === "explore-further") as {
      onClick?: (props: { closePopover: () => void }) => void;
    };

    await act(async () => {
      // Unjustified type cast. FIXME
      exploreAction?.onClick?.({ closePopover } as any);
    });

    expect(sendToastMock).toHaveBeenCalledWith(
      expect.objectContaining({ message: "Exploring further…" }),
    );
    expect(exploreFurtherMock).toHaveBeenCalledWith({
      id: 42,
      page_id: 7,
      explore_filters: [
        {
          operator: "=",
          field_ref: ["field", 1, null],
          value: "Gadget",
          display_value: "Gadget",
        },
      ],
    });
    expect(closePopover).toHaveBeenCalled();
    expect(trackExplorationExploreFurtherClicked).toHaveBeenCalledWith(
      42,
      "success",
    );
  });

  it("shows only explore further for brush click objects", () => {
    const { result } = renderMode();
    const actions = result.current.actionsForClick({
      brushRange: {
        type: "temporal",
        start: "2020-01-01T00:00:00",
        end: "2020-03-01T00:00:00",
      },
      column: createMockColumn({
        name: "CREATED_AT",
        source: "breakout",
        field_ref: ["field", 20, { "temporal-unit": "month" }],
      }),
      event: new MouseEvent("click"),
      settings: {},
    });

    expect(actions.map((action) => action.name)).toEqual(["explore-further"]);
  });

  it("shows an error toast when explore further fails", async () => {
    exploreFurtherMock.mockResolvedValue({ error: { status: 500 } });
    const { result } = renderMode();
    // Unjustified type cast. FIXME
    const exploreAction = result.current
      .actionsForClick(makeClicked())
      .find((action) => action.name === "explore-further") as {
      onClick?: (props: { closePopover: () => void }) => void;
    };

    await act(async () => {
      // Unjustified type cast. FIXME
      exploreAction?.onClick?.({ closePopover: jest.fn() } as any);
    });

    expect(sendToastMock).toHaveBeenLastCalledWith(
      expect.objectContaining({
        message: "Couldn't start a new exploration",
      }),
    );
    expect(trackExplorationExploreFurtherClicked).toHaveBeenCalledWith(
      42,
      "failure",
    );
  });

  it("creates a comment with highlighted context, highlight_label, and closes on success", async () => {
    const onClose = jest.fn();
    const { result } = renderMode();
    const Popover = getAddCommentPopover(
      result.current.actionsForClick(makeClicked()),
    );
    if (!Popover) {
      throw new Error("expected add-comment popover");
    }

    render(
      // Unjustified type cast. FIXME
      <Popover {...({ onClose } as unknown as ClickActionPopoverProps)} />,
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Submit comment" }),
    );

    expect(createCommentMock).toHaveBeenCalledWith(
      expect.objectContaining({
        target_id: 42,
        child_target_id: "7",
        context: {
          highlighted: {
            columnName: "count",
            dimensions: [{ columnName: "category", value: "Gadget" }],
          },
          exploration_query_ids: [101],
          highlight_label: "Gadget",
        },
      }),
    );
    expect(onClose).toHaveBeenCalled();
    expect(trackExplorationCommentCreated).toHaveBeenCalledWith(
      42,
      "chart_click",
    );
  });

  it("offers add-comment but not explore-further when queryType is omitted", () => {
    const { result } = renderMode({
      queryType: undefined,
    });
    const actions = result.current.actionsForClick(makeClicked());

    expect(actions.map((action) => action.name)).toEqual(["add-comment"]);
  });

  it("shows an error toast when comment creation fails", async () => {
    createCommentMock.mockResolvedValue({ error: { status: 500 } });
    const onClose = jest.fn();
    const { result } = renderMode();
    const Popover = getAddCommentPopover(
      result.current.actionsForClick(makeClicked()),
    );
    if (!Popover) {
      throw new Error("expected add-comment popover");
    }

    render(
      // Unjustified type cast. FIXME
      <Popover {...({ onClose } as unknown as ClickActionPopoverProps)} />,
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Submit comment" }),
    );

    expect(sendToastMock).toHaveBeenCalledWith(
      expect.objectContaining({ message: "Failed to add comment" }),
    );
    expect(onClose).not.toHaveBeenCalled();
    expect(trackExplorationCommentCreated).not.toHaveBeenCalled();
  });

  it("keeps a stable mode identity when comment drafts change", () => {
    const { result, rerender } = renderMode();
    const initialMode = result.current;

    rerender({ commentDrafts: { "7": createMockDocumentContent() } });

    expect(result.current).toBe(initialMode);
  });
});
