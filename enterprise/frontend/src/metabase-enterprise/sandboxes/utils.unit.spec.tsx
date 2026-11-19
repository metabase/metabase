import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  ParameterTarget,
  StructuredUserAttributes,
} from "metabase-types/api";
import { createMockCard, createMockTenant } from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import type { TestQuerySpec } from "metabase-types/api/query";

import { getExtraAttributes, unsetMissingRemappingTargets } from "./utils";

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
