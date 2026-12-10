import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  ParameterTarget,
  StructuredUserAttributes,
} from "metabase-types/api";
import {
  createMockCard,
  createMockSandboxQuestion,
  createMockTenant,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import type { TestQuerySpec } from "metabase-types/api/query";

import {
  getColumnRemappings,
  getExtraAttributes,
  getReachedQuestions,
  unsetMissingRemappingTargets,
} from "./utils";

const metadata = createMockMetadata({ databases: [createSampleDatabase()] });
const provider = createMetadataProvider({ metadata });

const createPeopleQuestion = (spec: Partial<TestQuerySpec["stages"][number]>) =>
  new Question(
    createMockCard({
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(provider, {
          stages: [{ source: { type: "table", id: PEOPLE_ID }, ...spec }],
        }),
      ),
    }),
    metadata,
  );

describe("unsetMissingRemappingTargets", () => {
  const EMAIL_TARGET: ParameterTarget = [
    "dimension",
    ["field", PEOPLE.EMAIL, null],
    { "stage-number": 0 },
  ];
  const EXPRESSION_TARGET: ParameterTarget = [
    "dimension",
    ["expression", "Domain", { "base-type": "type/Text" }],
    { "stage-number": 0 },
  ];

  it("unsets a remapping whose column was removed, and keeps the others", () => {
    const question = createPeopleQuestion({});

    expect(
      unsetMissingRemappingTargets(
        { foo: EMAIL_TARGET, bar: EXPRESSION_TARGET, "": null },
        question,
      ),
    ).toEqual({ foo: EMAIL_TARGET, bar: null, "": null });
  });

  it("keeps a remapping to a column the query still has", () => {
    const question = createPeopleQuestion({
      expressions: [
        { name: "Domain", value: { type: "column", name: "EMAIL" } },
      ],
    });

    expect(
      unsetMissingRemappingTargets({ bar: EXPRESSION_TARGET }, question),
    ).toEqual({ bar: EXPRESSION_TARGET });
  });

  it("matches a remapping to the stage its target names", () => {
    const createQuestion = (stages: TestQuerySpec["stages"]) =>
      new Question(
        createMockCard({
          dataset_query: Lib.toJsQuery(
            Lib.createTestQuery(provider, { stages }),
          ),
        }),
        metadata,
      );
    const firstStage: TestQuerySpec["stages"][number] = {
      source: { type: "table", id: PEOPLE_ID },
      limit: 50,
    };
    const secondStageTarget: ParameterTarget = [
      "dimension",
      ["field", "EMAIL", { "base-type": "type/Text" }],
      { "stage-number": 1 },
    ];

    expect(
      unsetMissingRemappingTargets(
        { foo: secondStageTarget, bar: EMAIL_TARGET },
        createQuestion([firstStage, { limit: 10 }]),
      ),
    ).toEqual({ foo: secondStageTarget, bar: EMAIL_TARGET });
    expect(
      unsetMissingRemappingTargets(
        { foo: secondStageTarget, bar: EMAIL_TARGET },
        createQuestion([firstStage]),
      ),
    ).toEqual({ foo: null, bar: EMAIL_TARGET });
  });

  it("keeps a field filter remapping stored without a stage number", () => {
    const question = new Question(
      createMockCard({
        dataset_query: Lib.createTestJsNativeQuery(provider, {
          query: "SELECT * FROM PEOPLE WHERE {{user}}",
          templateTags: {
            user: {
              id: "user-tag",
              type: "dimension",
              "field-id": PEOPLE.ID,
              "widget-type": "id",
            },
          },
        }),
      }),
      metadata,
    );
    const legacyTarget: ParameterTarget = [
      "dimension",
      ["template-tag", "user"],
    ];

    expect(
      unsetMissingRemappingTargets(
        { foo: legacyTarget, bar: ["dimension", ["template-tag", "gone"]] },
        question,
      ),
    ).toEqual({ foo: legacyTarget, bar: null });
  });
});

describe("getColumnRemappings", () => {
  const column: ParameterTarget = ["dimension", ["field", 1, null]];

  it("should drop the remappings to a variable or a field filter, and keep the rest", () => {
    expect(
      getColumnRemappings({
        variable: ["variable", ["template-tag", "state"]],
        fieldFilter: ["dimension", ["template-tag", "state"]],
        column,
        unset: null,
      }),
    ).toEqual({ column, unset: null });
  });

  it("should drop the remappings to a column of a stage other than the first", () => {
    const firstStage: ParameterTarget = [
      "dimension",
      ["field", 1, null],
      { "stage-number": 0 },
    ];
    expect(
      getColumnRemappings({
        firstStage,
        noStage: ["dimension", ["field", 1, null], {}],
        secondStage: ["dimension", ["field", 1, null], { "stage-number": 1 }],
        lastStage: ["dimension", ["field", 1, null], { "stage-number": -1 }],
      }),
    ).toEqual({ firstStage, noStage: ["dimension", ["field", 1, null], {}] });
  });

  it("should leave one empty remapping when nothing remains", () => {
    expect(
      getColumnRemappings({ foo: ["variable", ["template-tag", "state"]] }),
    ).toEqual({ "": null });
  });
});

describe("getReachedQuestions", () => {
  const lower = createMockSandboxQuestion({ id: 3 });
  const upper = createMockSandboxQuestion({ id: 2, question_ids: [3] });
  const replaced = createMockSandboxQuestion({ id: 4, question_ids: [3] });
  const questions = [replaced, upper, lower];

  it("returns the questions read at any depth, and none that nothing reads", () => {
    expect(getReachedQuestions([2], questions)).toEqual([upper, lower]);
  });

  it("returns each question once when two questions read it", () => {
    expect(getReachedQuestions([2, 4], questions)).toEqual(questions);
  });

  it("skips an id that no question has", () => {
    expect(getReachedQuestions([99, 3], questions)).toEqual([lower]);
  });
});

describe("getExtraAttributes", () => {
  it("synthesizes @tenant.slug as a system-defined, frozen attribute for new tenant users", () => {
    const tenant = createMockTenant({ slug: "ten01", attributes: {} });

    const attributes = getExtraAttributes(undefined, tenant);

    // must match what the backend returns for existing users so the
    // "This attribute is system defined" tooltip shows on the create form too
    expect(attributes?.["@tenant.slug"]).toEqual({
      value: "ten01",
      source: "system",
      frozen: true,
    });
  });

  it("synthesizes custom tenant attributes as overridable tenant attributes", () => {
    const tenant = createMockTenant({
      slug: "ten01",
      attributes: { region: "emea" },
    });

    const attributes = getExtraAttributes(undefined, tenant);

    expect(attributes?.region).toEqual({
      value: "emea",
      source: "tenant",
      frozen: false,
    });
  });

  it("returns existing structured attributes untouched when the slug is already present", () => {
    const tenant = createMockTenant({ slug: "ten01" });
    const structuredAttributes: StructuredUserAttributes = {
      "@tenant.slug": { value: "ten01", source: "system", frozen: true },
    };

    expect(getExtraAttributes(structuredAttributes, tenant)).toBe(
      structuredAttributes,
    );
  });

  it("returns structured attributes unchanged when there is no tenant", () => {
    const structuredAttributes: StructuredUserAttributes = {
      region: { value: "emea", source: "tenant", frozen: false },
    };

    expect(getExtraAttributes(structuredAttributes, undefined)).toBe(
      structuredAttributes,
    );
  });
});
