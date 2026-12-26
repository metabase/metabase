import { createMockMetadata } from "__support__/metadata";
import { createMockLocation } from "__support__/state";
import { getNextId } from "__support__/utils";
import { serializeCardForUrl } from "metabase/common/utils/card";
import type { DraftQuestionBuilder } from "metabase/metadata-store";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card, TableId } from "metabase-types/api";
import { createMockCard, createMockColumn } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  getModelColumnChanges,
  getModelColumnsToSave,
  getOverriddenProperties,
  getTableUrlForPristineQuestion,
  isNavigationAllowed,
} from ".";

const structuredQuery = Lib.createTestJsQuery(
  SAMPLE_PROVIDER,
  DEFAULT_TEST_QUERY,
);

const nativeQuery = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
  query: "SELECT 1",
});

const structuredCard = createMockCard({
  id: getNextId(),
  name: "structured question",
  dataset_query: structuredQuery,
});

const nativeCard = createMockCard({
  id: getNextId(),
  name: "native question",
  query_type: "native",
  dataset_query: nativeQuery,
});

const structuredModelCard = createMockCard({
  id: getNextId(),
  name: "structured model",
  type: "model",
  dataset_query: structuredQuery,
});

const nativeModelCard = createMockCard({
  id: getNextId(),
  name: "native model",
  type: "model",
  query_type: "native",
  dataset_query: nativeQuery,
});

const structuredMetricCard = createMockCard({
  id: getNextId(),
  name: "structured metric",
  type: "metric",
  dataset_query: structuredQuery,
});

const cards: Card[] = [
  structuredCard,
  nativeCard,
  structuredModelCard,
  nativeModelCard,
  structuredMetricCard,
];

const metadata = createMockMetadata({ questions: cards });

const structuredQuestion = new Question(structuredCard, metadata);

const nativeQuestion = new Question(nativeCard, metadata);

const structuredModelQuestion = new Question(structuredModelCard, metadata);

const nativeModelQuestion = new Question(nativeModelCard, metadata);

const structuredMetricQuestion = new Question(structuredMetricCard, metadata);

const questions: Question[] = [
  structuredQuestion,
  nativeQuestion,
  structuredModelQuestion,
  nativeModelQuestion,
  structuredMetricQuestion,
];

const anyLocation = createMockLocation({
  pathname: "/",
});

const newModelQueryTabLocation = createMockLocation({
  pathname: "/model/query",
});

const newModelColumnsTabLocation = createMockLocation({
  pathname: "/model/columns",
});

const newMetricQueryTabLocation = createMockLocation({
  pathname: "/metric/query",
});

const getRunModelLocation = (model: Question) =>
  createMockLocation({
    pathname: `/model/${model.id()}/query`,
    hash: `#${serializeCardForUrl(nativeModelCard)}`,
  });

const getViewModelLocations = (model: Question) => [
  createMockLocation({ pathname: `/model/${model.id()}` }),
  createMockLocation({ pathname: `/model/${model.slug()}` }),
];

const getEditModelLocations = (model: Question) => [
  createMockLocation({ pathname: `/model/${model.id()}/query` }),
  createMockLocation({ pathname: `/model/${model.slug()}/query` }),
  createMockLocation({ pathname: `/model/${model.id()}/columns` }),
  createMockLocation({ pathname: `/model/${model.slug()}/columns` }),
  createMockLocation({ pathname: `/model/${model.id()}/notebook` }),
  createMockLocation({ pathname: `/model/${model.slug()}/notebook` }),
];

const getAllModelLocations = (model: Question) => [
  ...getViewModelLocations(model),
  ...getEditModelLocations(model),
  getRunModelLocation(model),
];

const getRunMetricLocation = (metric: Question) =>
  createMockLocation({
    pathname: `/metric/${metric.id()}/query`,
    hash: `#${serializeCardForUrl(structuredMetricCard)}`,
  });

const getViewMetricLocations = (metric: Question) => [
  createMockLocation({ pathname: `/metric/${metric.id()}` }),
  createMockLocation({ pathname: `/metric/${metric.slug()}` }),
];

const getEditMetricLocations = (metric: Question) => [
  createMockLocation({ pathname: `/metric/${metric.id()}/query` }),
  createMockLocation({ pathname: `/metric/${metric.slug()}/query` }),
  createMockLocation({ pathname: `/metric/${metric.id()}/notebook` }),
  createMockLocation({ pathname: `/metric/${metric.slug()}/notebook` }),
];

const getAllMetricLocations = (metric: Question) => [
  ...getViewMetricLocations(metric),
  ...getEditMetricLocations(metric),
  getRunMetricLocation(metric),
];

const getStructuredQuestionLocations = (question: Question) => [
  createMockLocation({ pathname: `/question/${question.id()}` }),
  createMockLocation({ pathname: `/question/${question.slug()}` }),
  createMockLocation({ pathname: `/question/${question.id()}/notebook` }),
  createMockLocation({ pathname: `/question/${question.slug()}/notebook` }),
];

const getNativeQuestionLocations = (question: Question) => [
  createMockLocation({ pathname: `/question/${question.id()}` }),
  createMockLocation({ pathname: `/question/${question.slug()}` }),
];

const runModelLocation = createMockLocation({
  pathname: "/model",
  hash: `#${serializeCardForUrl(nativeModelCard)}`,
});

const runNewModelLocation = createMockLocation({
  pathname: "/model/query",
  hash: `#${serializeCardForUrl(nativeModelCard)}`,
});

const runMetricLocation = createMockLocation({
  pathname: "/metric",
  hash: `#${serializeCardForUrl(structuredMetricCard)}`,
});

const runNewMetricLocation = createMockLocation({
  pathname: "/metric/query",
  hash: `#${serializeCardForUrl(structuredMetricCard)}`,
});

const runQuestionLocation = createMockLocation({
  pathname: "/question",
  hash: `#${serializeCardForUrl(nativeCard)}`,
});

const getRunQuestionLocations = (question: Question) => [
  createMockLocation({
    pathname: `/question/${question.id()}`,
    hash: `#${serializeCardForUrl(nativeCard)}`,
  }),
  createMockLocation({
    pathname: `/question/${question.slug()}`,
    hash: `#${serializeCardForUrl(nativeCard)}`,
  }),
];

const runQuestionEditNotebookLocation = createMockLocation({
  pathname: "/question/notebook",
  hash: `#${serializeCardForUrl(nativeCard)}`,
});

describe("isNavigationAllowed", () => {
  describe("when there is no destination (i.e. it's a beforeunload event)", () => {
    const destination = undefined;

    it.each(questions)(
      "allows navigating away from creating new `$_card.name`",
      (question) => {
        const isNewQuestion = true;

        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(true);
      },
    );

    it.each(questions)(
      "allows navigating away from editing `$_card.name`",
      (question) => {
        const isNewQuestion = false;

        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(true);
      },
    );
  });

  describe("when there is no question", () => {
    const question = undefined;

    it.each([
      anyLocation,
      ...getAllModelLocations(structuredModelQuestion),
      ...getAllModelLocations(nativeModelQuestion),
      ...getAllMetricLocations(structuredMetricQuestion),
      ...getStructuredQuestionLocations(structuredQuestion),
      ...getNativeQuestionLocations(nativeQuestion),
      newModelQueryTabLocation,
      newModelColumnsTabLocation,
      newMetricQueryTabLocation,
      runModelLocation,
      runNewModelLocation,
      runMetricLocation,
      runNewMetricLocation,
      runQuestionLocation,
      ...getRunQuestionLocations(structuredQuestion),
      ...getRunQuestionLocations(nativeQuestion),
      runQuestionEditNotebookLocation,
    ])("allows navigating away to `$pathname`", (destination) => {
      expect(
        isNavigationAllowed({ destination, question, isNewQuestion: true }),
      ).toBe(true);
      expect(
        isNavigationAllowed({ destination, question, isNewQuestion: false }),
      ).toBe(true);
    });
  });

  describe("when creating new structured question", () => {
    const isNewQuestion = true;
    const question = structuredQuestion;

    describe("allows navigating away", () => {
      it.each([
        anyLocation,
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
        runModelLocation,
        runNewModelLocation,
        runMetricLocation,
        runNewMetricLocation,
        runQuestionLocation,
        ...getRunQuestionLocations(structuredQuestion),
        ...getRunQuestionLocations(nativeQuestion),
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(true);
      });
    });
  });

  describe("when creating new native question", () => {
    const isNewQuestion = true;
    const question = nativeQuestion;

    describe("allows to run the question", () => {
      it.each([
        runQuestionLocation,
        ...getRunQuestionLocations(nativeQuestion),
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(true);
      });
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        ...getRunQuestionLocations(structuredQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
        runModelLocation,
        runNewModelLocation,
        runMetricLocation,
        runNewMetricLocation,
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when editing structured question", () => {
    const isNewQuestion = false;
    const question = structuredQuestion;

    describe("allows to run the question", () => {
      it.each([
        runQuestionLocation,
        ...getRunQuestionLocations(structuredQuestion),
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(true);
      });
    });

    it("allows to run the question and then edit it again", () => {
      const destination = runQuestionEditNotebookLocation;

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    describe("allows to open the question and the notebook editor", () => {
      it.each(getStructuredQuestionLocations(question))(
        "to `$pathname`",
        (destination) => {
          expect(
            isNavigationAllowed({ destination, question, isNewQuestion }),
          ).toBe(true);
        },
      );
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        ...getRunQuestionLocations(nativeQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when editing native question", () => {
    const isNewQuestion = false;
    const question = nativeQuestion;

    describe("allows to run the question", () => {
      it.each([
        runQuestionLocation,
        ...getRunQuestionLocations(nativeQuestion),
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(true);
      });
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        ...getRunQuestionLocations(structuredQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
        runModelLocation,
        runNewModelLocation,
        runMetricLocation,
        runNewMetricLocation,
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when creating new model", () => {
    const isNewQuestion = true;
    const question = structuredModelQuestion;

    describe("allows navigating between model query & columns tabs", () => {
      it.each([newModelQueryTabLocation, newModelColumnsTabLocation])(
        "to `$pathname`",
        (destination) => {
          expect(
            isNavigationAllowed({ destination, question, isNewQuestion }),
          ).toBe(true);
        },
      );
    });

    it("allows to run the model", () => {
      const destination = runNewModelLocation;

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        runQuestionLocation,
        ...getRunQuestionLocations(structuredQuestion),
        ...getRunQuestionLocations(nativeQuestion),
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when editing structured model", () => {
    const isNewQuestion = false;
    const question = structuredModelQuestion;

    describe("allows navigating between model query & columns tabs", () => {
      it.each(getEditModelLocations(question))(
        "to `$pathname`",
        (destination) => {
          expect(
            isNavigationAllowed({ destination, question, isNewQuestion }),
          ).toBe(true);
        },
      );
    });

    it("allows to run the model", () => {
      const destination = runModelLocation;

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    it("allows to run edited model", () => {
      const destination = getRunModelLocation(structuredModelQuestion);

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getViewModelLocations(question),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
        runMetricLocation,
        runNewMetricLocation,
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when editing native-query model", () => {
    const isNewQuestion = false;
    const question = nativeModelQuestion;

    describe("allows navigating between model query & columns tabs", () => {
      it.each(getEditModelLocations(question))(
        "to `$pathname`",
        (destination) => {
          expect(
            isNavigationAllowed({ destination, question, isNewQuestion }),
          ).toBe(true);
        },
      );
    });

    it("allows to run the model", () => {
      const destination = runModelLocation;

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    it("allows to run edited model", () => {
      const destination = getRunModelLocation(nativeModelQuestion);

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getViewModelLocations(question),
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
        runMetricLocation,
        runNewMetricLocation,
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when creating new metric", () => {
    const isNewQuestion = true;
    const question = structuredMetricQuestion;

    it("allows current route", () => {
      expect(
        isNavigationAllowed({
          destination: newMetricQueryTabLocation,
          question,
          isNewQuestion,
        }),
      ).toBe(true);
    });

    it("allows to run the metric", () => {
      const destination = runNewMetricLocation;

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getViewMetricLocations(question),
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getAllMetricLocations(structuredMetricQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        runQuestionLocation,
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });

  describe("when editing structured metric", () => {
    const isNewQuestion = false;
    const question = structuredMetricQuestion;

    describe("allows navigating between metric query & columns tabs", () => {
      it.each(getEditMetricLocations(question))(
        "to `$pathname`",
        (destination) => {
          expect(
            isNavigationAllowed({ destination, question, isNewQuestion }),
          ).toBe(true);
        },
      );
    });

    it("allows to run the metric", () => {
      const destination = runMetricLocation;

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    it("allows to run edited metric", () => {
      const destination = getRunMetricLocation(structuredMetricQuestion);

      expect(
        isNavigationAllowed({ destination, question, isNewQuestion }),
      ).toBe(true);
    });

    describe("disallows all other navigation", () => {
      it.each([
        anyLocation,
        ...getViewMetricLocations(question),
        ...getAllModelLocations(structuredModelQuestion),
        ...getAllModelLocations(nativeModelQuestion),
        ...getStructuredQuestionLocations(structuredQuestion),
        ...getNativeQuestionLocations(nativeQuestion),
        newModelQueryTabLocation,
        newModelColumnsTabLocation,
        newMetricQueryTabLocation,
        runQuestionEditNotebookLocation,
      ])("to `$pathname`", (destination) => {
        expect(
          isNavigationAllowed({ destination, question, isNewQuestion }),
        ).toBe(false);
      });
    });
  });
});

describe("getTableUrlForPristineQuestion", () => {
  const tableMetadata = createMockMetadata({
    databases: [createSampleDatabase()],
  });

  // What `selectQuestionFromOptsBuilder` gives the thunk, over test metadata.
  const buildDraftQuestion: DraftQuestionBuilder = (opts) =>
    Question.create({ ...opts, metadata: tableMetadata });

  const createPristineQuestion = (tableId: TableId) =>
    Question.create({
      DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
      DEPRECATED_RAW_MBQL_tableId: tableId,
      metadata: tableMetadata,
    });

  const pristineOrders = createPristineQuestion(ORDERS_ID);

  it("returns the /table/:slug URL for a table's pristine default question", () => {
    expect(
      getTableUrlForPristineQuestion(pristineOrders, buildDraftQuestion),
    ).toBe("/table/2-orders");
    expect(
      getTableUrlForPristineQuestion(
        createPristineQuestion(PRODUCTS_ID),
        buildDraftQuestion,
      ),
    ).toBe("/table/1-products");
  });

  it("returns null once the query is modified", () => {
    const withLimit = pristineOrders.setQuery(
      Lib.limit(pristineOrders.query(), -1, 10),
    );
    expect(
      getTableUrlForPristineQuestion(withLimit, buildDraftQuestion),
    ).toBeNull();
  });

  it("returns null when the display is changed", () => {
    expect(
      getTableUrlForPristineQuestion(
        pristineOrders.setDisplay("bar"),
        buildDraftQuestion,
      ),
    ).toBeNull();
  });

  it("returns null when visualization settings are set", () => {
    const withSettings = pristineOrders.setCard({
      ...pristineOrders.card(),
      visualization_settings: { "table.pivot": true },
    });
    expect(
      getTableUrlForPristineQuestion(withSettings, buildDraftQuestion),
    ).toBeNull();
  });

  it("returns null for a saved question", () => {
    expect(
      getTableUrlForPristineQuestion(
        pristineOrders.setId(1),
        buildDraftQuestion,
      ),
    ).toBeNull();
  });

  it("returns null for a native question", () => {
    const native = pristineOrders.setCard({
      ...pristineOrders.card(),
      query_type: "native",
      dataset_query: nativeQuery,
    });
    expect(
      getTableUrlForPristineQuestion(native, buildDraftQuestion),
    ).toBeNull();
  });
});

describe("getOverriddenProperties", () => {
  it("adds a changed property and removes a cleared one", () => {
    expect(
      getOverriddenProperties({
        storedColumn: createMockColumn({
          overridden_properties: ["display_name", "description"],
        }),
        changes: { semantic_type: "type/Score", description: "" },
        isNative: false,
      }),
    ).toEqual(["display_name", "semantic_type"]);
  });

  it("is empty for a column that the model has not saved", () => {
    expect(
      getOverriddenProperties({ storedColumn: undefined, isNative: false }),
    ).toEqual([]);
  });

  it("stays absent for a saved column without a list until a property is cleared", () => {
    const storedColumn = createMockColumn();

    expect(
      getOverriddenProperties({
        storedColumn,
        changes: { display_name: "New name" },
        isNative: false,
      }),
    ).toBeUndefined();
    expect(
      getOverriddenProperties({
        storedColumn,
        changes: { display_name: "" },
        isNative: false,
      }),
    ).toEqual([
      "description",
      "semantic_type",
      "fk_target_field_id",
      "visibility_type",
      "settings",
    ]);
  });

  it("removes settings only when no overridden setting is left", () => {
    const changes = { settings: { currency: undefined } };

    expect(
      getOverriddenProperties({
        storedColumn: createMockColumn({
          settings: { currency: "EUR", number_style: "currency" },
          overridden_properties: ["settings"],
        }),
        changes,
        isNative: false,
      }),
    ).toEqual(["settings"]);
    expect(
      getOverriddenProperties({
        storedColumn: createMockColumn({
          settings: { currency: "EUR" },
          overridden_properties: ["settings"],
        }),
        changes,
        isNative: false,
      }),
    ).toEqual([]);
  });
});

describe("getModelColumnChanges", () => {
  const storedColumn = createMockColumn({
    name: "TOTAL",
    display_name: "Saved name",
    description: "Not overridden",
    overridden_properties: ["display_name"],
  });

  it("takes only the overridden properties from the saved column", () => {
    expect(
      getModelColumnChanges({
        storedColumn,
        changes: undefined,
        isNative: false,
        hasOriginalValues: true,
      }),
    ).toEqual({
      display_name: "Saved name",
      overridden_properties: ["display_name"],
    });
  });

  it("leaves a cleared property to the result column when it has the original value", () => {
    expect(
      getModelColumnChanges({
        storedColumn,
        changes: { display_name: "" },
        isNative: false,
        hasOriginalValues: true,
      }),
    ).toEqual({ overridden_properties: [] });
  });

  it("resets a cleared property when the original value is not known", () => {
    expect(
      getModelColumnChanges({
        storedColumn,
        changes: { display_name: "", semantic_type: null },
        isNative: false,
        hasOriginalValues: false,
      }),
    ).toEqual({
      display_name: "TOTAL",
      semantic_type: null,
      overridden_properties: [],
    });
  });
});

describe("getModelColumnsToSave", () => {
  it("keeps the list of the saved column and gives an empty one to a new column", () => {
    const [saved, legacy, added] = getModelColumnsToSave({
      columns: ["A", "B", "C"].map((name) => createMockColumn({ name })),
      storedColumns: [
        createMockColumn({
          name: "A",
          overridden_properties: ["description"],
        }),
        createMockColumn({ name: "B" }),
      ],
      isNative: false,
    });

    expect(saved.overridden_properties).toEqual(["description"]);
    expect(legacy.overridden_properties).toBeUndefined();
    expect(added.overridden_properties).toEqual([]);
  });
});
