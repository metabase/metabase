import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import { dayjs } from "metabase/dayjs";
import {
  createBlock,
  createExploration,
  createPage,
  createQuery,
  createThread,
} from "metabase/explorations/test-utils";
import type { ExplorationQueryStatus } from "metabase-types/api";
import { createMockComment } from "metabase-types/api/mocks/comment";

import type { ExplorationTreeNode, ExplorationTreePage } from "./utils";
import {
  EXPLORATION_SUMMARY_TREE_ID,
  getCompactRelativeTime,
  getExplorationSidebarModel,
  getExplorationSidebarTabsInfo,
  getShimmerDelayStyle,
  isHiddenTreeItem,
  pickInitialSidebarEntity,
  pickInitialSidebarPage,
} from "./utils";

function sidebarModel({
  exploration,
  tab = "all",
  comments,
  showHidden = false,
  sortOrder,
  ...createOpts
}: {
  exploration?: ReturnType<typeof createExploration>;
  tab?: keyof ReturnType<typeof getExplorationSidebarTabsInfo>;
  comments?: Parameters<typeof getExplorationSidebarTabsInfo>[1];
  showHidden?: boolean;
  sortOrder?: Parameters<typeof getExplorationSidebarModel>[0]["sortOrder"];
} & Parameters<typeof createExploration>[0] = {}) {
  const resolvedExploration = exploration ?? createExploration(createOpts);
  return getExplorationSidebarModel({
    exploration: resolvedExploration,
    selectedSidebarTab: tab,
    tabsInfo: getExplorationSidebarTabsInfo(resolvedExploration, comments),
    showHidden,
    sortOrder,
  });
}

function sidebarTree(opts: Parameters<typeof sidebarModel>[0] = {}) {
  return sidebarModel(opts).tree;
}

function getMetricHeadings(tree: ReturnType<typeof sidebarTree>) {
  return tree[0]?.children ?? [];
}

function getLeafIds(
  heading: ITreeNodeItem<ExplorationTreeNode> | undefined,
): string[] {
  return (heading?.children ?? [])
    .filter((child) => child.data?.type === "page")
    .map((child) => String(child.id));
}

function getPageData(
  heading: ITreeNodeItem<ExplorationTreeNode> | undefined,
  pageId: string,
): ExplorationTreePage | undefined {
  const leaf = heading?.children?.find((child) => child.id === pageId);
  return leaf?.data?.type === "page" ? leaf.data : undefined;
}

function getAllPageIds(tree: ReturnType<typeof sidebarTree>): string[] {
  const ids: string[] = [];
  function walk(nodes: ITreeNodeItem<ExplorationTreeNode>[]) {
    for (const node of nodes) {
      if (node.data?.type === "page") {
        ids.push(node.data.page_id);
      }
      if (node.children?.length) {
        walk(node.children);
      }
    }
  }
  walk(tree);
  return ids;
}

function hasSummaryNode(tree: ReturnType<typeof sidebarTree>): boolean {
  return tree.some(
    (node) =>
      node.id === EXPLORATION_SUMMARY_TREE_ID || node.data?.type === "document",
  );
}

describe("getExplorationSidebarTree sorting", () => {
  const METRIC_A_BLOCK_ID = 10;
  const METRIC_B_BLOCK_ID = 20;

  it("orders done pages by interestingness descending", () => {
    const low = createQuery({
      id: 1,
      name: "Low",
      status: "done",
      interestingness_score: 0.2,
    });
    const high = createQuery({
      id: 2,
      name: "High",
      status: "done",
      interestingness_score: 0.9,
    });

    const tree = sidebarTree({
      queries: [low, high],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 1,
              name: "Low",
              position: 0,
              query_ids: [low.id],
            }),
            createPage({
              id: 2,
              name: "High",
              position: 1,
              query_ids: [high.id],
            }),
          ],
        }),
      ],
    });

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["2", "1"]);
  });

  it("orders pages and headings alphabetically by name when sortOrder is 'alphabetical'", () => {
    // Banana scores higher than Apple, but alphabetical sort must win.
    const banana = createQuery({
      id: 1,
      name: "Banana",
      status: "done",
      interestingness_score: 0.9,
    });
    const apple = createQuery({
      id: 2,
      name: "Apple",
      status: "done",
      interestingness_score: 0.2,
    });

    const exploration = createExploration({
      queries: [banana, apple],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({ id: 1, name: "Banana", query_ids: [banana.id] }),
            createPage({ id: 2, name: "Apple", query_ids: [apple.id] }),
          ],
        }),
      ],
    });

    const tree = sidebarTree({ exploration, sortOrder: "alphabetical" });

    // Apple (id 2, lower score) sorts before Banana (id 1) by name.
    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["2", "1"]);
  });

  it("prefers settled pages over running pages even when one sibling query already scored highly", () => {
    const doneSegment = createQuery({
      id: 1,
      name: "Revenue (US)",
      status: "done",
      interestingness_score: 0.99,
    });
    const pendingSegment = createQuery({
      id: 2,
      name: "Revenue (EU)",
      status: "pending",
    });
    const doneSingleton = createQuery({
      id: 3,
      name: "Done but less interesting",
      status: "done",
      interestingness_score: 0.2,
    });

    const tree = sidebarTree({
      queries: [doneSegment, pendingSegment, doneSingleton],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 100,
              name: "Revenue by region",
              position: 0,
              query_ids: [doneSegment.id, pendingSegment.id],
            }),
            createPage({
              id: 3,
              name: "Done but less interesting",
              position: 1,
              query_ids: [doneSingleton.id],
            }),
          ],
        }),
      ],
    });

    const heading = getMetricHeadings(tree)[0];

    expect(getLeafIds(heading)).toEqual(["3", "100"]);
    expect(getPageData(heading, "100")).toMatchObject({
      status: "running",
      interestingness_score: null,
    });
    expect(getPageData(heading, "3")).toMatchObject({
      status: "done",
      interestingness_score: 0.2,
    });
  });

  it("orders siblings done, then running, then error", () => {
    const done = createQuery({ id: 1, name: "Done", status: "done" });
    const running = createQuery({ id: 2, name: "Running", status: "pending" });
    const error = createQuery({
      id: 3,
      name: "Error",
      status: "error",
      error_message: "boom",
    });

    const tree = sidebarTree({
      queries: [error, running, done],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 3,
              name: "Error",
              position: 0,
              query_ids: [error.id],
            }),
            createPage({
              id: 2,
              name: "Running",
              position: 1,
              query_ids: [running.id],
            }),
            createPage({
              id: 1,
              name: "Done",
              position: 2,
              query_ids: [done.id],
            }),
          ],
        }),
      ],
    });

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["1", "2", "3"]);
  });

  it("orders zero-row pages with errors at the bottom", () => {
    const done = createQuery({
      id: 1,
      name: "Done",
      status: "done",
    });
    const running = createQuery({ id: 2, name: "Running", status: "pending" });
    const empty = createQuery({
      id: 3,
      name: "Empty",
      status: "done",
      row_count: 0,
    });

    const tree = sidebarTree({
      queries: [empty, running, done],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 3,
              name: "Empty",
              position: 0,
              query_ids: [empty.id],
            }),
            createPage({
              id: 2,
              name: "Running",
              position: 1,
              query_ids: [running.id],
            }),
            createPage({
              id: 1,
              name: "Done",
              position: 2,
              query_ids: [done.id],
            }),
          ],
        }),
      ],
    });

    const heading = getMetricHeadings(tree)[0];
    expect(getLeafIds(heading)).toEqual(["1", "2", "3"]);
    expect(getPageData(heading, "3")).toMatchObject({ status: "error" });
  });

  it("orders metric headings by their best settled child score", () => {
    const metricALeaf = createQuery({
      id: 1,
      name: "Metric A leaf",
      status: "done",
      interestingness_score: 0.9,
    });
    const metricBLeaf = createQuery({
      id: 2,
      name: "Metric B leaf",
      status: "done",
      interestingness_score: 0.3,
    });

    const tree = sidebarTree({
      queries: [metricBLeaf, metricALeaf],
      blocks: [
        createBlock({
          id: METRIC_B_BLOCK_ID,
          name: "Metric B",
          position: 0,
          pages: [
            createPage({
              id: 2,
              name: "Metric B leaf",
              position: 0,
              query_ids: [metricBLeaf.id],
            }),
          ],
        }),
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 1,
          pages: [
            createPage({
              id: 1,
              name: "Metric A leaf",
              position: 0,
              query_ids: [metricALeaf.id],
            }),
          ],
        }),
      ],
    });

    expect(getMetricHeadings(tree).map((heading) => heading.id)).toEqual([
      String(METRIC_A_BLOCK_ID),
      String(METRIC_B_BLOCK_ID),
    ]);
  });

  it("tiebreaks equal scores by page id", () => {
    const first = createQuery({
      id: 1,
      name: "First",
      status: "done",
      interestingness_score: 0.5,
    });
    const second = createQuery({
      id: 2,
      name: "Second",
      status: "done",
      interestingness_score: 0.5,
    });

    const tree = sidebarTree({
      queries: [first, second],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 2,
              name: "First",
              position: 0,
              query_ids: [first.id],
            }),
            createPage({
              id: 1,
              name: "Second",
              position: 1,
              query_ids: [second.id],
            }),
          ],
        }),
      ],
    });

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["1", "2"]);
  });

  it("sorts follow-up thread pages by the initial thread's interestingness scores", () => {
    const sharedCardId = 1;
    const countryDim = "dim-country";
    const planDim = "dim-plan";

    const initialCountry = createQuery({
      id: 1,
      name: "Revenue by country",
      status: "done",
      card_id: sharedCardId,
      dimension_id: countryDim,
      interestingness_score: 0.9,
    });
    const initialPlan = createQuery({
      id: 2,
      name: "Revenue by plan",
      status: "done",
      card_id: sharedCardId,
      dimension_id: planDim,
      interestingness_score: 0.2,
    });

    const followUpPlan = createQuery({
      id: 3,
      name: "Revenue by plan (TX)",
      status: "done",
      exploration_thread_id: 2,
      card_id: sharedCardId,
      dimension_id: planDim,
      interestingness_score: 0.99,
    });
    const followUpCountry = createQuery({
      id: 4,
      name: "Revenue by country (TX)",
      status: "done",
      exploration_thread_id: 2,
      card_id: sharedCardId,
      dimension_id: countryDim,
      interestingness_score: 0.01,
    });

    const exploration = createExploration({
      threads: [
        createThread({
          id: 1,
          position: 0,
          queries: [initialCountry, initialPlan],
          blocks: [
            createBlock({
              id: METRIC_A_BLOCK_ID,
              name: "Revenue",
              position: 0,
              pages: [
                createPage({
                  id: 100,
                  name: "By country",
                  position: 0,
                  query_ids: [initialCountry.id],
                }),
                createPage({
                  id: 101,
                  name: "By plan",
                  position: 1,
                  query_ids: [initialPlan.id],
                }),
              ],
            }),
          ],
        }),
        createThread({
          id: 2,
          name: "State = TX",
          position: 1,
          source_page_id: 100,
          queries: [followUpPlan, followUpCountry],
          blocks: [
            createBlock({
              id: 30,
              name: "Revenue",
              position: 0,
              pages: [
                createPage({
                  id: 200,
                  name: "By plan",
                  position: 0,
                  query_ids: [followUpPlan.id],
                }),
                createPage({
                  id: 201,
                  name: "By country",
                  position: 1,
                  query_ids: [followUpCountry.id],
                }),
              ],
            }),
          ],
        }),
      ],
    });

    const tree = sidebarTree({ exploration });
    const followUpNode = tree.find((node) => node.id === 2);
    const followUpPageIds = (followUpNode?.children ?? [])
      .filter((child) => child.data?.type === "page")
      .map((child) => String(child.id));

    expect(followUpPageIds).toEqual(["201", "200"]);
    expect(
      followUpNode?.children?.find((child) => child.id === "201")?.data,
    ).toMatchObject({
      type: "page",
      interestingness_score: 0.9,
    });
    expect(
      followUpNode?.children?.find((child) => child.id === "200")?.data,
    ).toMatchObject({
      type: "page",
      interestingness_score: 0.2,
    });
  });

  it("uses the max effective score across grouped queries, preferring contextual over heuristic", () => {
    const groupedLowContextual = createQuery({
      id: 1,
      name: "Revenue (US)",
      status: "done",
      card_id: 1,
      dimension_id: "dim-region",
      interestingness_score: 0.9,
      contextual_interestingness_score: 0.4,
    });
    const groupedHighContextual = createQuery({
      id: 2,
      name: "Revenue (EU)",
      status: "done",
      card_id: 1,
      dimension_id: "dim-region",
      interestingness_score: 0.3,
      contextual_interestingness_score: 0.85,
    });

    const tree = sidebarTree({
      queries: [groupedLowContextual, groupedHighContextual],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({
              id: 100,
              name: "Revenue by region",
              position: 0,
              query_ids: [groupedLowContextual.id, groupedHighContextual.id],
            }),
          ],
        }),
      ],
    });

    expect(getPageData(getMetricHeadings(tree)[0], "100")).toMatchObject({
      status: "done",
      interestingness_score: 0.85,
    });
  });
});

describe("getExplorationSidebarTree passes BE-computed names through", () => {
  const BLOCK_ID = 30;

  it("uses the block's name for the heading and each page's name for sub-items", () => {
    const country = createQuery({
      id: 1,
      name: "Country",
      status: "done",
      interestingness_score: 0.9,
    });
    const plan = createQuery({
      id: 2,
      name: "Plan",
      status: "done",
      interestingness_score: 0.8,
    });

    const tree = sidebarTree({
      queries: [country, plan],
      blocks: [
        createBlock({
          id: BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({
              id: 10,
              name: "Country",
              position: 0,
              query_ids: [country.id],
            }),
            createPage({
              id: 11,
              name: "Plan",
              position: 1,
              query_ids: [plan.id],
            }),
          ],
        }),
      ],
    });

    const heading = getMetricHeadings(tree)[0];
    expect(heading?.name).toBe("Revenue");
    expect((heading?.children ?? []).map((child) => child.name)).toEqual([
      "Country",
      "Plan",
    ]);
  });
});

describe("pickInitialSidebarPage", () => {
  const METRIC_A_BLOCK_ID = 10;

  it("picks a fully settled page over a page still waiting on a sibling query", () => {
    const doneSegment = createQuery({
      id: 1,
      name: "Revenue (US)",
      status: "done",
      interestingness_score: 0.99,
    });
    const pendingSegment = createQuery({
      id: 2,
      name: "Revenue (EU)",
      status: "pending",
    });
    const doneSingleton = createQuery({
      id: 3,
      name: "Done but less interesting",
      status: "done",
      interestingness_score: 0.2,
    });

    const tree = sidebarTree({
      queries: [doneSegment, pendingSegment, doneSingleton],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 100,
              name: "Revenue by region",
              position: 0,
              query_ids: [doneSegment.id, pendingSegment.id],
            }),
            createPage({
              id: 3,
              name: "Done but less interesting",
              position: 1,
              query_ids: [doneSingleton.id],
            }),
          ],
        }),
      ],
    });

    expect(pickInitialSidebarPage(tree)).toBe("3");
  });
});

describe("pickInitialSidebarEntity", () => {
  const METRIC_A_BLOCK_ID = 10;

  function treeWithSummary(isPlaceholder: boolean) {
    const done = createQuery({
      id: 3,
      name: "Done page",
      status: "done",
      interestingness_score: 0.2,
    });
    const exploration = createExploration({
      queries: [done],
      blocks: [
        createBlock({
          id: METRIC_A_BLOCK_ID,
          name: "Metric A",
          position: 0,
          pages: [
            createPage({
              id: 3,
              name: "Done page",
              position: 0,
              query_ids: [done.id],
            }),
          ],
        }),
      ],
    });
    exploration.document = {
      id: 99,
      name: "Summary",
      exploration_id: exploration.id,
      creator_id: 1,
      content_type: "application/json+vnd.prose-mirror",
      is_placeholder: isPlaceholder,
      created_at: "2026-01-01T00:00:00Z",
      updated_at: "2026-01-01T00:00:00Z",
    };
    return {
      tree: sidebarTree({ exploration }),
      document: exploration.document,
    };
  }

  it("prefers Summary when is_placeholder is false", () => {
    const { tree, document } = treeWithSummary(false);
    expect(pickInitialSidebarEntity(tree, document)).toEqual({
      type: "summary",
    });
  });

  it("falls back to the first page while Summary is still a placeholder", () => {
    const { tree, document } = treeWithSummary(true);
    expect(pickInitialSidebarEntity(tree, document)).toEqual({
      type: "page",
      id: "3",
    });
  });

  it("prepends Summary as the first tree node", () => {
    const { tree } = treeWithSummary(true);
    expect(tree[0]?.data?.type).toBe("document");
    expect(tree[0]?.id).toBe(EXPLORATION_SUMMARY_TREE_ID);
    expect(tree[0]?.name).toBe("Summary");
  });
});

describe("getExplorationSidebarTree inherits a heading status from its pages", () => {
  const METRIC_BLOCK_ID = 10;

  function buildTree(statuses: ExplorationQueryStatus[]) {
    const queries = statuses.map((status, i) =>
      createQuery({ id: i + 1, name: `Q${i + 1}`, status }),
    );
    return sidebarTree({
      queries,
      blocks: [
        createBlock({
          id: METRIC_BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: queries.map((q, i) =>
            createPage({
              id: q.id,
              name: q.name ?? "",
              position: i,
              query_ids: [q.id],
            }),
          ),
        }),
      ],
    });
  }

  function statusOf(node: ITreeNodeItem<ExplorationTreeNode> | undefined) {
    return node?.data?.type === "heading" ? node.data.status : undefined;
  }

  const threadStatus = (tree: ReturnType<typeof buildTree>) =>
    statusOf(tree[0]);
  const headingStatus = (tree: ReturnType<typeof buildTree>) =>
    statusOf(getMetricHeadings(tree)[0]);

  it("is running while any page query is still loading", () => {
    const tree = buildTree(["pending", "done"]);
    expect(headingStatus(tree)).toBe("running");
    expect(threadStatus(tree)).toBe("running");
  });

  it("is error once all pages are settled and one or more errored", () => {
    const tree = buildTree(["done", "error"]);
    expect(headingStatus(tree)).toBe("error");
    expect(threadStatus(tree)).toBe("error");
  });

  it("is done when all page queries are done", () => {
    const tree = buildTree(["done", "done"]);
    expect(headingStatus(tree)).toBe("done");
    expect(threadStatus(tree)).toBe("done");
  });

  it("uses the terminal server thread status instead of shimmering 'running' when the thread has no queries", () => {
    const tree = sidebarTree({
      queries: [createQuery({ id: 1, name: "Q1", status: "done" })],
      thread: { status: "failed", completed_at: "2026-04-30T00:01:00Z" },
    });
    // A finished thread must never read as "running" (which shimmers), even with zero queries.
    expect(threadStatus(tree)).toBe("error");
  });
});

describe("getExplorationSidebarTree omits failed variant pages", () => {
  const BLOCK_ID = 10;
  const DEFAULT_PAGE_ID = 1;
  const VARIANT_PAGE_ID = 2;

  function treeWithDefaultAndVariant(
    defaultQuery: ReturnType<typeof createQuery>,
    variantQuery: ReturnType<typeof createQuery>,
  ) {
    return sidebarTree({
      queries: [defaultQuery, variantQuery],
      blocks: [
        createBlock({
          id: BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({
              id: DEFAULT_PAGE_ID,
              name: "Created At",
              position: 0,
              query_ids: [defaultQuery.id],
            }),
            createPage({
              id: VARIANT_PAGE_ID,
              name: "Created At (Hour of day)",
              position: 1,
              query_ids: [variantQuery.id],
            }),
          ],
        }),
      ],
    });
  }

  it("omits an errored variant when a default query exists for the same metric and dimension", () => {
    const tree = treeWithDefaultAndVariant(
      createQuery({
        id: 1,
        name: "Created At",
        status: "done",
        card_id: 10,
        dimension_id: "created_at",
      }),
      createQuery({
        id: 2,
        name: "Created At (Hour of day)",
        status: "error",
        error_message: "boom",
        card_id: 10,
        dimension_id: "created_at",
        query_type: "temporal-pattern-hour",
      }),
    );

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["1"]);
  });

  it("keeps a variant page as errored when only some of its queries failed", () => {
    const combo = { card_id: 10, dimension_id: "created_at" };
    const variant = {
      ...combo,
      name: "Created At (Hour of day)",
      query_type: "temporal-pattern-hour" as const,
    };
    const tree = sidebarTree({
      queries: [
        createQuery({ ...combo, id: 1, name: "Created At", status: "done" }),
        createQuery({ ...variant, id: 2, status: "done", row_count: 7 }),
        createQuery({ ...variant, id: 3, status: "error" }),
      ],
      blocks: [
        createBlock({
          id: BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({
              id: DEFAULT_PAGE_ID,
              name: "Created At",
              position: 0,
              query_ids: [1],
            }),
            createPage({
              id: VARIANT_PAGE_ID,
              name: "Created At (Hour of day)",
              position: 1,
              query_ids: [2, 3],
            }),
          ],
        }),
      ],
    });

    const [heading] = getMetricHeadings(tree);
    expect(getLeafIds(heading)).toEqual(["1", "2"]);
    expect(heading.children?.[1].data).toMatchObject({ status: "error" });
  });

  it("omits a zero-row variant when a default query exists for the same combo", () => {
    const tree = treeWithDefaultAndVariant(
      createQuery({
        id: 1,
        name: "Created At",
        status: "done",
        card_id: 10,
        dimension_id: "created_at",
        row_count: 5,
      }),
      createQuery({
        id: 2,
        name: "Created At (Hour of day)",
        status: "done",
        card_id: 10,
        dimension_id: "created_at",
        query_type: "temporal-pattern-hour",
        row_count: 0,
      }),
    );

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["1"]);
  });

  it("keeps an errored top-n-other page when there is no default for that combo", () => {
    const variant = createQuery({
      id: 2,
      name: "User ID (Top values + Other)",
      status: "error",
      error_message: "boom",
      card_id: 10,
      dimension_id: "user_id",
      query_type: "top-n-other",
    });
    const tree = sidebarTree({
      queries: [variant],
      blocks: [
        createBlock({
          id: BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({
              id: VARIANT_PAGE_ID,
              name: "User ID (Top values + Other)",
              position: 0,
              query_ids: [variant.id],
            }),
          ],
        }),
      ],
    });

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["2"]);
  });

  it("keeps an errored default page", () => {
    const erroredDefault = createQuery({
      id: 1,
      name: "Created At",
      status: "error",
      error_message: "boom",
      card_id: 10,
      dimension_id: "created_at",
    });
    const tree = sidebarTree({
      queries: [erroredDefault],
      blocks: [
        createBlock({
          id: BLOCK_ID,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({
              id: DEFAULT_PAGE_ID,
              name: "Created At",
              position: 0,
              query_ids: [erroredDefault.id],
            }),
          ],
        }),
      ],
    });

    expect(getLeafIds(getMetricHeadings(tree)[0])).toEqual(["1"]);
  });
});

describe("getExplorationSidebarTree last-activity timestamps", () => {
  function headingData(node: ITreeNodeItem<ExplorationTreeNode> | undefined) {
    return node?.data?.type === "heading" ? node.data : undefined;
  }

  it("derives the thread heading's last activity from the newest query finished_at", () => {
    const tree = sidebarTree({
      queries: [
        createQuery({
          id: 1,
          name: "Q1",
          status: "done",
          finished_at: "2026-04-28T10:00:00Z",
        }),
        createQuery({
          id: 2,
          name: "Q2",
          status: "done",
          finished_at: "2026-04-30T12:00:00Z",
        }),
        createQuery({ id: 3, name: "Q3", status: "pending" }),
      ],
    });

    expect(headingData(tree[0])?.lastActivityAt).toBe("2026-04-30T12:00:00Z");
  });

  it("leaves last activity undefined when no query has finished", () => {
    const tree = sidebarTree({
      queries: [createQuery({ id: 1, name: "Q1", status: "pending" })],
    });

    expect(headingData(tree[0])?.lastActivityAt).toBeUndefined();
  });
});

describe("getCompactRelativeTime", () => {
  it("formats recent timestamps compactly", () => {
    expect(getCompactRelativeTime(dayjs().toISOString())).toBe("now");
    expect(
      getCompactRelativeTime(dayjs().subtract(2, "minute").toISOString()),
    ).toBe("2m");
    expect(
      getCompactRelativeTime(dayjs().subtract(5, "hour").toISOString()),
    ).toBe("5h");
    expect(
      getCompactRelativeTime(dayjs().subtract(3, "day").toISOString()),
    ).toBe("3d");
    expect(
      getCompactRelativeTime(dayjs().subtract(2, "week").toISOString()),
    ).toBe("2w");
    expect(
      getCompactRelativeTime(dayjs().subtract(3, "month").toISOString()),
    ).toBe("3mo");
    expect(
      getCompactRelativeTime(dayjs().subtract(2, "year").toISOString()),
    ).toBe("2y");
  });

  it("shows weeks (not '0mo') for a 4-week gap that hasn't completed a calendar month", () => {
    // now = Feb 25, then = Jan 28: 28 days = 4 weeks, but 0 calendar months.
    jest.useFakeTimers().setSystemTime(new Date("2026-02-25T00:00:00Z"));
    try {
      expect(getCompactRelativeTime("2026-01-28T00:00:00Z")).toBe("4w");
    } finally {
      jest.useRealTimers();
    }
  });

  it("shows months once a full calendar month has elapsed", () => {
    jest.useFakeTimers().setSystemTime(new Date("2026-03-01T00:00:00Z"));
    try {
      expect(getCompactRelativeTime("2026-01-28T00:00:00Z")).toBe("1mo");
    } finally {
      jest.useRealTimers();
    }
  });
});

describe("getExplorationSidebarTabsInfo", () => {
  const BLOCK_ID = 10;
  const STARRED_PAGE_ID = 1;
  const UNSTARRED_PAGE_ID = 2;
  const DISCUSSED_PAGE_ID = 3;

  const starredQuery = createQuery({
    id: 1,
    name: "Starred",
    status: "done",
  });
  const unstarredQuery = createQuery({
    id: 2,
    name: "Unstarred",
    status: "done",
  });
  const discussedQuery = createQuery({
    id: 3,
    name: "Discussed",
    status: "done",
  });

  const mixedPagesExploration = createExploration({
    queries: [starredQuery, unstarredQuery, discussedQuery],
    blocks: [
      createBlock({
        id: BLOCK_ID,
        name: "Revenue",
        position: 0,
        pages: [
          createPage({
            id: STARRED_PAGE_ID,
            name: "Starred",
            position: 0,
            query_ids: [starredQuery.id],
            starred: true,
          }),
          createPage({
            id: UNSTARRED_PAGE_ID,
            name: "Unstarred",
            position: 1,
            query_ids: [unstarredQuery.id],
            starred: false,
          }),
          createPage({
            id: DISCUSSED_PAGE_ID,
            name: "Discussed",
            position: 2,
            query_ids: [discussedQuery.id],
          }),
        ],
      }),
    ],
  });

  describe("stars filter", () => {
    it("includes only pages marked starred on the backend", () => {
      const tree = sidebarTree({
        exploration: mixedPagesExploration,
        tab: "stars",
      });

      expect(getAllPageIds(tree)).toEqual([String(STARRED_PAGE_ID)]);
    });

    it("shows no pages when nothing is starred", () => {
      const exploration = createExploration({
        queries: [unstarredQuery],
        blocks: [
          createBlock({
            id: BLOCK_ID,
            name: "Revenue",
            position: 0,
            pages: [
              createPage({
                id: UNSTARRED_PAGE_ID,
                name: "Unstarred",
                position: 0,
                query_ids: [unstarredQuery.id],
                starred: false,
              }),
            ],
          }),
        ],
      });

      // The initial thread heading is always retained, but it carries no pages.
      expect(getAllPageIds(sidebarTree({ exploration, tab: "stars" }))).toEqual(
        [],
      );
    });
  });

  describe("discussions filter", () => {
    it("includes only pages referenced by string child_target_id comments", () => {
      const comments = [
        createMockComment({
          target_type: "exploration",
          target_id: mixedPagesExploration.id,
          child_target_id: String(DISCUSSED_PAGE_ID),
        }),
      ];

      const tree = sidebarTree({
        exploration: mixedPagesExploration,
        tab: "discussions",
        comments,
      });

      expect(getAllPageIds(tree)).toEqual([String(DISCUSSED_PAGE_ID)]);
    });

    it("shows no pages when there are no page comments", () => {
      // The initial thread heading is always retained, but it carries no pages.
      expect(
        getAllPageIds(
          sidebarTree({
            exploration: mixedPagesExploration,
            tab: "discussions",
          }),
        ),
      ).toEqual([]);
    });
  });

  describe("summary document visibility", () => {
    function explorationWithSummary() {
      const exploration = createExploration({
        queries: [starredQuery, discussedQuery],
        blocks: [
          createBlock({
            id: BLOCK_ID,
            name: "Revenue",
            position: 0,
            pages: [
              createPage({
                id: STARRED_PAGE_ID,
                name: "Starred",
                position: 0,
                query_ids: [starredQuery.id],
                starred: true,
              }),
              createPage({
                id: DISCUSSED_PAGE_ID,
                name: "Discussed",
                position: 1,
                query_ids: [discussedQuery.id],
              }),
            ],
          }),
        ],
      });
      exploration.document = {
        id: 99,
        name: "Summary",
        exploration_id: exploration.id,
        creator_id: 1,
        content_type: "application/json+vnd.prose-mirror",
        is_placeholder: false,
        created_at: "2026-01-01T00:00:00Z",
        updated_at: "2026-01-01T00:00:00Z",
      };
      return exploration;
    }

    it("includes Summary on the All tab", () => {
      const tree = sidebarTree({
        exploration: explorationWithSummary(),
        tab: "all",
      });
      expect(hasSummaryNode(tree)).toBe(true);
      expect(tree[0]?.id).toBe(EXPLORATION_SUMMARY_TREE_ID);
    });

    it("excludes Summary from the Stars tab", () => {
      const tree = sidebarTree({
        exploration: explorationWithSummary(),
        tab: "stars",
      });
      expect(hasSummaryNode(tree)).toBe(false);
      expect(getAllPageIds(tree)).toEqual([String(STARRED_PAGE_ID)]);
    });

    it("excludes Summary from the Discussions tab", () => {
      const exploration = explorationWithSummary();
      const comments = [
        createMockComment({
          target_type: "exploration",
          target_id: exploration.id,
          child_target_id: String(DISCUSSED_PAGE_ID),
        }),
      ];
      const tree = sidebarTree({
        exploration,
        tab: "discussions",
        comments,
      });
      expect(hasSummaryNode(tree)).toBe(false);
      expect(getAllPageIds(tree)).toEqual([String(DISCUSSED_PAGE_ID)]);
    });
  });
});

describe("hidden pages", () => {
  const HIDDEN_PAGE_ID = 9001;
  const VISIBLE_PAGE_ID = 9002;

  const hiddenQuery = createQuery({
    id: 9101,
    name: "Hidden query",
    status: "done",
  });
  const visibleQuery = createQuery({
    id: 9102,
    name: "Visible query",
    status: "done",
  });

  const explorationWithHiddenPage = createExploration({
    queries: [hiddenQuery, visibleQuery],
    blocks: [
      createBlock({
        id: 1,
        name: "Revenue",
        pages: [
          createPage({
            id: HIDDEN_PAGE_ID,
            name: "Hidden page",
            query_ids: [hiddenQuery.id],
            hidden: true,
          }),
          createPage({
            id: VISIBLE_PAGE_ID,
            name: "Visible page",
            query_ids: [visibleQuery.id],
          }),
        ],
      }),
    ],
  });

  it("threads the hidden flag onto page tree data", () => {
    const heading = getMetricHeadings(
      sidebarTree({
        exploration: explorationWithHiddenPage,
        showHidden: true,
      }),
    )[0];
    expect(getPageData(heading, String(HIDDEN_PAGE_ID))?.hidden).toBe(true);
    expect(getPageData(heading, String(VISIBLE_PAGE_ID))?.hidden).toBe(false);
  });

  it("isHiddenTreeItem is true only for hidden pages, never headings", () => {
    const heading = getMetricHeadings(
      sidebarTree({
        exploration: explorationWithHiddenPage,
        showHidden: true,
      }),
    )[0];
    const hiddenNode = heading?.children?.find(
      (child) => child.id === String(HIDDEN_PAGE_ID),
    );
    const visibleNode = heading?.children?.find(
      (child) => child.id === String(VISIBLE_PAGE_ID),
    );
    expect(hiddenNode != null && isHiddenTreeItem(hiddenNode)).toBe(true);
    expect(visibleNode != null && isHiddenTreeItem(visibleNode)).toBe(false);
    expect(heading != null && isHiddenTreeItem(heading)).toBe(false);
  });

  it("excludes hidden pages when the filter drops them, keeps them otherwise", () => {
    expect(
      getAllPageIds(sidebarTree({ exploration: explorationWithHiddenPage })),
    ).toEqual([String(VISIBLE_PAGE_ID)]);

    expect(
      getAllPageIds(
        sidebarTree({
          exploration: explorationWithHiddenPage,
          showHidden: true,
        }),
      ).sort(),
    ).toEqual([String(HIDDEN_PAGE_ID), String(VISIBLE_PAGE_ID)].sort());
  });

  it("prunes a heading whose only pages are hidden", () => {
    const onlyHidden = createExploration({
      queries: [hiddenQuery],
      blocks: [
        createBlock({
          id: 1,
          name: "Revenue",
          pages: [
            createPage({
              id: HIDDEN_PAGE_ID,
              name: "Hidden page",
              query_ids: [hiddenQuery.id],
              hidden: true,
            }),
          ],
        }),
      ],
    });
    // The block heading is pruned; the initial thread heading is retained but
    // carries no block headings.
    expect(getMetricHeadings(sidebarTree({ exploration: onlyHidden }))).toEqual(
      [],
    );
  });
});

describe("group pageIds", () => {
  it("collects page ids onto thread and metric-group headings", () => {
    const q1 = createQuery({ id: 1, name: "Q1", status: "done" });
    const q2 = createQuery({ id: 2, name: "Q2", status: "done" });

    const thread1 = createThread({
      id: 1,
      queries: [q1],
      blocks: [
        createBlock({
          id: 10,
          name: "Block A",
          pages: [createPage({ id: 101, name: "P1", query_ids: [q1.id] })],
        }),
      ],
    });
    const thread2 = createThread({
      id: 2,
      queries: [q2],
      blocks: [
        createBlock({
          id: 20,
          name: "Block B",
          pages: [createPage({ id: 202, name: "P2", query_ids: [q2.id] })],
        }),
      ],
    });

    const exploration = {
      ...createExploration(),
      threads: [thread1, thread2],
    };
    const tree = sidebarTree({ exploration });

    expect(tree[0]?.data?.type).toBe("heading");
    // Unjustified type cast. FIXME
    expect((tree[0]?.data as { pageIds?: number[] }).pageIds).toEqual([101]);

    // Unjustified type cast. FIXME
    expect((tree[1]?.data as { pageIds?: number[] }).pageIds).toEqual([202]);

    const blockHeading = tree[1]?.children?.[0];
    // Unjustified type cast. FIXME
    expect((blockHeading?.data as { pageIds?: number[] }).pageIds).toEqual([
      202,
    ]);
  });

  it("collects every descendant page id onto the thread heading", () => {
    const q1 = createQuery({ id: 1, name: "Q1", status: "done" });
    const q2 = createQuery({ id: 2, name: "Q2", status: "done" });
    const tree = sidebarTree({
      queries: [q1, q2],
      blocks: [
        createBlock({
          id: 10,
          name: "Block A",
          pages: [createPage({ id: 101, name: "P1", query_ids: [q1.id] })],
        }),
        createBlock({
          id: 20,
          name: "Block B",
          pages: [createPage({ id: 202, name: "P2", query_ids: [q2.id] })],
        }),
      ],
    });

    expect(
      // Unjustified type cast. FIXME
      ((tree[0]?.data as { pageIds?: number[] }).pageIds ?? []).toSorted(
        (a, b) => a - b,
      ),
    ).toEqual([101, 202]);
  });

  it("flags a heading allHidden only when every page beneath it is hidden", () => {
    const q1 = createQuery({ id: 1, name: "Q1", status: "done" });
    const q2 = createQuery({ id: 2, name: "Q2", status: "done" });
    const tree = sidebarTree({
      queries: [q1, q2],
      showHidden: true,
      blocks: [
        createBlock({
          id: 10,
          name: "All hidden",
          pages: [
            createPage({
              id: 101,
              name: "P1",
              query_ids: [q1.id],
              hidden: true,
            }),
          ],
        }),
        createBlock({
          id: 20,
          name: "Mixed",
          pages: [createPage({ id: 202, name: "P2", query_ids: [q2.id] })],
        }),
      ],
    });

    const headings = getMetricHeadings(tree);
    const allHiddenOf = (name: string) =>
      // Unjustified type cast. FIXME
      (
        headings.find((h) => h.name === name)?.data as {
          allHidden?: boolean;
        }
      ).allHidden;

    expect(allHiddenOf("All hidden")).toBe(true);
    expect(allHiddenOf("Mixed")).toBe(false);
    // the thread heading mixes a hidden and a visible page → not all hidden
    // Unjustified type cast. FIXME
    expect((tree[0]?.data as { allHidden?: boolean }).allHidden).toBe(false);
  });
});

describe("getExplorationSidebarTree sub-exploration nesting", () => {
  // Threads created via explore-further carry the page they were drilled
  // from (source_page_id); the tree nests them under the thread owning that
  // page — except drills off the initial investigation, which stay top-level.
  const initialThread = () =>
    createThread({
      id: 1,
      position: 0,
      queries: [createQuery({ id: 1, name: "Revenue", status: "done" })],
      blocks: [
        createBlock({
          id: 10,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({ id: 100, name: "State", position: 0, query_ids: [1] }),
          ],
        }),
      ],
    });

  // A follow-up drill copies a single metric ("Revenue"); its thread name is
  // just the drill path ("State = TX").
  const followUpThread = () =>
    createThread({
      id: 2,
      name: "State = TX",
      position: 1,
      source_page_id: 100,
      queries: [createQuery({ id: 2, name: "Revenue", status: "done" })],
      blocks: [
        createBlock({
          id: 20,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({ id: 200, name: "User", position: 0, query_ids: [2] }),
          ],
        }),
      ],
    });

  it("keeps a drill off the initial thread top-level", () => {
    const exploration = createExploration({
      threads: [initialThread(), followUpThread()],
    });

    const tree = sidebarTree({ exploration });

    const followUpNode = tree.find((node) => node.id === 2);
    // The redundant "Revenue" metric-group row is folded away; its page is
    // surfaced directly under the branch.
    expect((followUpNode?.children ?? []).map((child) => child.name)).toEqual([
      "User",
    ]);
    expect(followUpNode?.data).toMatchObject({
      headingKind: "sub-exploration",
      pageIds: [200],
      allHidden: false,
    });
  });

  it("nests a drill-of-drill under its parent thread", () => {
    // Sub-exploration drilled from the follow-up's page (200) — it should nest
    // under thread 2 and not repeat the "Revenue" metric in its heading.
    const nestedThread = createThread({
      id: 3,
      name: "City = Austin",
      position: 2,
      source_page_id: 200,
      queries: [createQuery({ id: 3, name: "Revenue", status: "done" })],
      blocks: [
        createBlock({
          id: 30,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({ id: 300, name: "Plan", position: 0, query_ids: [3] }),
          ],
        }),
      ],
    });
    const exploration = createExploration({
      threads: [initialThread(), followUpThread(), nestedThread],
    });

    const tree = sidebarTree({ exploration });

    // The nested drill is not a top-level node...
    expect(tree.map((node) => node.id)).toEqual([1, 2]);
    const followUpNode = tree.find((node) => node.id === 2);

    // ...it hangs off its parent thread, after the parent's own charts.
    const nestedNode = followUpNode?.children?.find((node) => node.id === 3);
    // The redundant metric-group row is still folded away.
    expect((nestedNode?.children ?? []).map((child) => child.name)).toEqual([
      "Plan",
    ]);
  });

  it("keeps a thread with an unresolvable source page top-level", () => {
    // Threads drilled before lineage was persisted have no source_page_id (or
    // one pointing at a page that no longer exists) — they stay top-level.
    const orphanThread = createThread({
      id: 4,
      name: "Old drill",
      position: 1,
      source_page_id: 99999,
      queries: [createQuery({ id: 4, name: "Revenue", status: "done" })],
      blocks: [
        createBlock({
          id: 40,
          name: "Revenue",
          position: 0,
          pages: [
            createPage({ id: 400, name: "Plan", position: 0, query_ids: [4] }),
          ],
        }),
      ],
    });
    const exploration = createExploration({
      threads: [initialThread(), orphanThread],
    });

    const tree = sidebarTree({ exploration });

    expect(tree.map((node) => node.id)).toEqual([1, 4]);
    // No parent to derive a metric prefix from — and no folding trigger, so
    // the bare thread name and its metric group stay as-is.
    expect(tree[1]?.name).toBe("Old drill");
  });
});

describe("getShimmerDelayStyle", () => {
  const delayMs = (seed: string | number) =>
    parseFloat(String(Object.values(getShimmerDelayStyle(seed))[0]));

  it("returns the same delay for the same seed, whether string or number", () => {
    expect(getShimmerDelayStyle(7)).toEqual(getShimmerDelayStyle(7));
    expect(getShimmerDelayStyle("7")).toEqual(getShimmerDelayStyle(7));
  });

  it("starts mid-cycle: a negative ms delay within one shimmer period", () => {
    for (const seed of [1, "42", "heading-3"]) {
      const style = getShimmerDelayStyle(seed);
      expect(String(Object.values(style)[0])).toMatch(/^-\d+ms$/);
      expect(delayMs(seed)).toBeLessThanOrEqual(0);
      expect(delayMs(seed)).toBeGreaterThan(-2500);
    }
  });

  it("spreads sequential ids across the period instead of clustering them", () => {
    const delays = [1, 2, 3, 4, 5, 6, 7, 8].map(delayMs);

    expect(new Set(delays).size).toBe(delays.length);
    expect(Math.max(...delays) - Math.min(...delays)).toBeGreaterThan(1000);
  });
});

describe("getExplorationSidebarModel", () => {
  function explorationWithEmptyFollowUp(followUpStatus: "pending" | "running") {
    const existingQuery = createQuery({
      id: 1,
      name: "Existing chart",
      status: "done",
    });
    return createExploration({
      threads: [
        createThread({
          id: 1,
          status: "completed",
          completed_at: "2026-04-30T00:01:00Z",
          queries: [existingQuery],
          blocks: [
            createBlock({
              id: 1,
              name: "Revenue",
              pages: [
                createPage({
                  id: 1,
                  name: "Existing chart",
                  query_ids: [1],
                  starred: true,
                }),
              ],
            }),
          ],
        }),
        createThread({
          id: 2,
          status: followUpStatus,
          started_at: "2026-04-30T00:00:00Z",
          position: 1,
          queries: [],
          blocks: [],
        }),
      ],
    });
  }

  it.each(["pending", "running"] as const)(
    "treats an empty %s initial thread as a full-sidebar loading state on the All tab",
    (status) => {
      expect(
        sidebarModel({
          queries: [],
          thread: { status, started_at: "2026-04-30T00:00:00Z" },
        }).contentMode,
      ).toBe("loading");
    },
  );

  it.each(["pending", "running"] as const)(
    "keeps an empty %s follow-up thread on the All tab so its loading row is visible",
    (status) => {
      const exploration = explorationWithEmptyFollowUp(status);
      const model = sidebarModel({ exploration });

      expect(model.contentMode).toBe("tree");
      expect(model.tree.map((node) => node.id)).toEqual([1, 2]);
      expect(model.tree[1]?.data).toMatchObject({
        type: "heading",
        headingKind: "sub-exploration",
      });
      expect(model.tree[1]?.children ?? []).toHaveLength(0);
    },
  );

  it.each(["pending", "running"] as const)(
    "does not keep an empty %s follow-up thread on the Stars tab",
    (status) => {
      const exploration = explorationWithEmptyFollowUp(status);
      const model = sidebarModel({ exploration, tab: "stars" });

      expect(model.contentMode).toBe("tree");
      expect(model.tree.map((node) => node.id)).toEqual([1]);
    },
  );

  it("detects permission denial from forbidden thread status", () => {
    expect(
      sidebarModel({
        queries: [],
        thread: {
          status: "forbidden",
          completed_at: "2026-04-30T00:01:00Z",
        },
      }).contentMode,
    ).toBe("forbidden");
  });

  it.each(["failed", "canceled"] as const)(
    "keeps an empty %s initial thread on the All tab so Restart stays reachable",
    (status) => {
      const model = sidebarModel({
        queries: [],
        thread: {
          status,
          completed_at: "2026-04-30T00:01:00Z",
          ...(status === "canceled"
            ? { canceled_at: "2026-04-30T00:01:00Z" }
            : {}),
        },
      });

      expect(model.contentMode).toBe("tree");
      expect(model.tree).toHaveLength(1);
      expect(model.tree[0]?.data).toMatchObject({
        type: "heading",
        headingKind: "root",
        status: status === "failed" ? "error" : "canceled",
      });
      expect(model.tree[0]?.children ?? []).toHaveLength(0);
    },
  );

  it("still prunes an empty planner-empty thread on the All tab", () => {
    const model = sidebarModel({
      queries: [],
      thread: {
        status: "empty",
        completed_at: "2026-04-30T00:01:00Z",
      },
    });

    expect(model.contentMode).toBe("empty");
    expect(model.tree).toHaveLength(0);
  });

  it("does not keep an empty failed thread on the Stars tab", () => {
    const model = sidebarModel({
      queries: [],
      thread: {
        status: "failed",
        completed_at: "2026-04-30T00:01:00Z",
      },
      tab: "stars",
    });

    expect(model.contentMode).toBe("empty");
    expect(model.tree).toHaveLength(0);
  });

  it("detects all-hidden when the tab filter matches only hidden pages", () => {
    const hiddenQuery = createQuery({
      id: 9,
      name: "Hidden chart",
      status: "done",
    });
    const model = sidebarModel({
      queries: [hiddenQuery],
      blocks: [
        createBlock({
          id: 1,
          name: "Revenue",
          pages: [
            createPage({
              id: 900,
              name: "Hidden chart",
              query_ids: [9],
              hidden: true,
              starred: true,
            }),
          ],
        }),
      ],
      thread: {
        status: "completed",
        completed_at: "2026-04-30T00:01:00Z",
      },
      tab: "stars",
    });

    expect(model.contentMode).toBe("all-hidden");
  });
});
