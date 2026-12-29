import {
  createMockCollection,
  createMockQueryAction,
} from "metabase-types/api/mocks";

import {
  getDataActions,
  getModelActions,
  sortAndGroupModelActions,
} from "./utils";

const testActions = [
  createMockQueryAction({ id: 2, name: "Bear Action", model_id: 1 }),
  createMockQueryAction({ id: 4, name: "Dog Action", model_id: 2 }),
  createMockQueryAction({ id: 3, name: "Cat Action", model_id: 2 }),
  createMockQueryAction({ id: 5, name: "Elephant Action", model_id: 3 }),
  createMockQueryAction({ id: 1, name: "aardvark Action", model_id: 1 }),
];

describe("Actions > ActionPicker", () => {
  describe("sortAndGroupModelActions", () => {
    it("should sort actions by name within each model", () => {
      const sortedGroupedActions = sortAndGroupModelActions(testActions);

      expect(sortedGroupedActions).toEqual({
        1: [testActions[4], testActions[0]],
        2: [testActions[2], testActions[1]],
        3: [testActions[3]],
      });
    });
  });

  describe("getModelActions", () => {
    it("keeps only the actions of a model", () => {
      const modelAction = createMockQueryAction({ id: 1, model_id: 1 });
      const dataAction = createMockQueryAction({ id: 2, model_id: null });

      expect(getModelActions([modelAction, dataAction])).toEqual([modelAction]);
    });
  });

  describe("getDataActions", () => {
    it("keeps the unarchived actions without a model in the root or a data actions collection, by name", () => {
      const folder = createMockCollection({
        id: 10,
        namespace: "data-actions",
      });
      const inFolder = createMockQueryAction({
        id: 1,
        name: "b in folder",
        model_id: null,
        collection_id: 10,
      });
      const atRoot = createMockQueryAction({
        id: 2,
        name: "A at root",
        model_id: null,
        collection_id: null,
      });
      const actions = [
        inFolder,
        atRoot,
        createMockQueryAction({ id: 3, name: "of a model", model_id: 7 }),
        createMockQueryAction({
          id: 4,
          name: "in a data app",
          model_id: null,
          collection_id: 20,
        }),
        createMockQueryAction({
          id: 5,
          name: "archived",
          model_id: null,
          archived: true,
        }),
      ];

      expect(getDataActions(actions, [folder])).toEqual([atRoot, inFolder]);
    });
  });
});
