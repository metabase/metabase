import type { TreeItem } from "metabase/data-studio/common/types";
import {
  type HttpActionRowDecoration,
  PLUGIN_DATA_APPS,
  reinitialize,
} from "metabase/plugins";
import type { HttpActionListItem } from "metabase-types/api";
import {
  createMockCollection,
  createMockHttpAction,
  createMockImplicitQueryAction,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import { buildActiveActionTree, buildArchivedActionTree } from "./utils";

const LOCKED_ACTION_ID = 22;

function decorate(action: HttpActionListItem): HttpActionRowDecoration {
  return {
    icon: "network",
    badge: `${action.name} badge`,
    isLocked: action.id === LOCKED_ACTION_ID,
  };
}

function findNode(tree: TreeItem[], id: string): TreeItem | undefined {
  for (const node of tree) {
    const found = node.id === id ? node : findNode(node.children ?? [], id);
    if (found !== undefined) {
      return found;
    }
  }
  return undefined;
}

const ROOT = createMockCollection({
  id: "root",
  name: "Data actions",
  namespace: "data-actions",
});
const FOLDER = createMockCollection({
  id: 10,
  name: "Billing",
  namespace: "data-actions",
  parent_id: null,
});

beforeEach(() => {
  PLUGIN_DATA_APPS.decorateHttpActionRow = decorate;
});

afterEach(() => {
  reinitialize();
});

describe("buildActiveActionTree", () => {
  it("should list the top-level folders and actions without a model, with folder actions nested", () => {
    const tree = buildActiveActionTree(
      [ROOT, FOLDER],
      [
        createMockQueryAction({ id: 1, name: "At root", collection_id: null }),
        createMockQueryAction({ id: 2, name: "In folder", collection_id: 10 }),
      ],
    );

    expect(tree).toMatchObject([
      {
        id: "collection:10",
        children: [{ id: "action:2", model: "action" }],
      },
      { id: "action:1", model: "action" },
    ]);
  });

  it("should leave out model actions and actions outside data actions folders", () => {
    const tree = buildActiveActionTree(
      [ROOT],
      [
        createMockImplicitQueryAction({ id: 3, model_id: 5 }),
        createMockQueryAction({ id: 4, collection_id: 99 }),
      ],
    );

    expect(tree).toEqual([]);
  });

  it("should build no tree without a readable root", () => {
    expect(
      buildActiveActionTree(
        [FOLDER],
        [createMockQueryAction({ id: 1, collection_id: 10 })],
      ),
    ).toEqual([]);
  });

  it("shows HTTP actions with the row decorator's badge and lock, and other actions undecorated", () => {
    const tree = buildActiveActionTree(
      [ROOT, FOLDER],
      [
        createMockHttpAction({
          id: 21,
          name: "requestDiscount",
          collection_id: 10,
        }),
        createMockHttpAction({
          id: LOCKED_ACTION_ID,
          name: "postUpdate",
          collection_id: null,
        }),
        createMockQueryAction({ id: 1, name: "At root", collection_id: null }),
      ],
    );

    expect(findNode(tree, "action:21")).toMatchObject({
      badge: "requestDiscount badge",
      isLocked: false,
      data: { id: 21, model: "action", collection_id: 10 },
    });
    expect(findNode(tree, `action:${LOCKED_ACTION_ID}`)).toMatchObject({
      badge: "postUpdate badge",
      isLocked: true,
    });
    expect(findNode(tree, "action:1")?.isLocked).toBeUndefined();
  });
});

describe("buildArchivedActionTree", () => {
  it("should list archived folders and the archived data actions outside of them", () => {
    const archivedFolder = { ...FOLDER, archived: true };
    const tree = buildArchivedActionTree(
      [archivedFolder],
      [
        createMockQueryAction({ id: 5, collection_id: 10, archived: true }),
        createMockQueryAction({ id: 6, collection_id: null, archived: true }),
        createMockQueryAction({ id: 7, collection_id: 99, archived: true }),
      ],
      [],
    );

    expect(tree.map((node) => node.id)).toEqual(["collection:10", "action:6"]);
    expect(tree[0].children?.map((node) => node.id)).toEqual(["action:5"]);
  });

  it("shows archived HTTP actions with the row decorator", () => {
    const tree = buildArchivedActionTree(
      [],
      [
        createMockHttpAction({
          id: LOCKED_ACTION_ID,
          collection_id: null,
          archived: true,
        }),
      ],
      [],
    );

    expect(tree).toMatchObject([
      { id: `action:${LOCKED_ACTION_ID}`, isLocked: true },
    ]);
  });
});
