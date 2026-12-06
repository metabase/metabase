import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_METADATA,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card, Parameter, ParameterTarget } from "metabase-types/api";
import {
  createMockCard,
  createMockDashboardCard,
  createMockField,
  createMockParameter,
  createMockVirtualCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE,
  PRODUCTS,
  PRODUCTS_ID,
  REVIEWS,
  REVIEWS_ID,
  createOrdersCreatedAtDatasetColumn,
  createOrdersIdDatasetColumn,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";
import type {
  TestNativeQuerySpec,
  TestQuerySpec,
} from "metabase-types/api/query";

import {
  type ParameterMappingOption,
  getMappingOptionByTarget,
  getParameterMappingOptions,
} from "./mapping-options";

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
});
const provider = createMetadataProvider({ metadata });

function structured(spec: TestQuerySpec) {
  return createMockCard({
    dataset_query: Lib.toJsQuery(Lib.createTestQuery(provider, spec)),
  });
}

function native(spec: TestNativeQuerySpec) {
  return createMockCard({
    dataset_query: Lib.toJsQuery(Lib.createTestNativeQuery(provider, spec)),
  });
}

describe("parameters/utils/mapping-options", () => {
  describe("getParameterMappingOptions", () => {
    describe("structured model", () => {
      const modelCard = createMockCard({
        id: 123,
        name: "Orders Model",
        type: "model",
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(provider, {
            stages: [{ source: { type: "table", id: ORDERS_ID } }],
          }),
        ),
        result_metadata: [
          createOrdersCreatedAtDatasetColumn({
            display_name: "~*~Created At~*~",
          }),
        ],
      });
      const modelMetadata = createMockMetadata({
        databases: [createSampleDatabase()],
        questions: [modelCard],
      });

      it("should return fields from the model's result metadata, as though it is already nested", () => {
        const options = getParameterMappingOptions(
          new Question(modelCard, modelMetadata),
          createMockParameter({ type: "date/single" }),
          modelCard,
        );

        expect(options).toEqual([
          {
            icon: "calendar",
            isForeign: false,
            name: "~*~Created At~*~",
            sectionName: "Orders Model",
            target: [
              "dimension",
              ["field", "CREATED_AT", { "base-type": "type/DateTime" }],
              { "stage-number": 0 },
            ],
          },
        ]);
      });
    });

    describe("native model", () => {
      it("should not return mapping options for native models", () => {
        const card = createMockCard({
          ...native({ query: "SELECT * FROM ORDERS" }),
          type: "model",
        });
        const metadata = createMockMetadata({
          databases: [createSampleDatabase()],
          questions: [
            {
              ...card,
              result_metadata: [
                createOrdersIdDatasetColumn(),
                createOrdersCreatedAtDatasetColumn(),
              ],
            },
          ],
        });
        const question = new Question(card, metadata);
        const parameter = createMockParameter({ type: "number/=" });

        const options = getParameterMappingOptions(question, parameter, card);
        expect(options).toHaveLength(0);
      });
    });

    describe("structured query", () => {
      it("should return field-id and fk-> dimensions", () => {
        const card = structured({
          stages: [{ source: { type: "table", id: REVIEWS_ID } }],
        });
        const options = getParameterMappingOptions(
          new Question(card, metadata),
          createMockParameter({ type: "date/single" }),
          card,
        );
        expect(options).toEqual([
          {
            sectionName: "Reviews",
            icon: "calendar",
            name: "Created At",
            target: [
              "dimension",
              ["field", REVIEWS.CREATED_AT, { "base-type": "type/DateTime" }],
              { "stage-number": 0 },
            ],
            isForeign: false,
          },
          {
            sectionName: "Product",
            name: "Created At",
            icon: "calendar",
            target: [
              "dimension",
              [
                "field",
                PRODUCTS.CREATED_AT,
                {
                  "base-type": "type/DateTime",
                  "source-field": REVIEWS.PRODUCT_ID,
                },
              ],
              { "stage-number": 0 },
            ],
            isForeign: true,
          },
        ]);
      });

      it("should also return fields from explicitly joined tables", () => {
        const card = structured({
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              joins: [
                {
                  source: { type: "table", id: PRODUCTS_ID },
                  strategy: "left-join",
                  conditions: [
                    {
                      operator: "=",
                      left: {
                        type: "column",
                        name: "PRODUCT_ID",
                      },
                      right: {
                        type: "column",
                        name: "ID",
                      },
                    },
                  ],
                },
              ],
            },
          ],
        });
        const options = getParameterMappingOptions(
          new Question(card, metadata),
          createMockParameter({ type: "date/single" }),
          card,
        );
        expect(options).toEqual([
          {
            sectionName: "Orders",
            name: "Created At",
            icon: "calendar",
            target: [
              "dimension",
              ["field", ORDERS.CREATED_AT, { "base-type": "type/DateTime" }],
              { "stage-number": 0 },
            ],
            isForeign: false,
          },
          {
            sectionName: "Products",
            name: "Created At",
            icon: "calendar",
            target: [
              "dimension",
              [
                "field",
                PRODUCTS.CREATED_AT,
                { "base-type": "type/DateTime", "join-alias": "Products" },
              ],
              { "stage-number": 0 },
            ],
            isForeign: true,
          },
          {
            sectionName: "User",
            name: "Birth Date",
            icon: "calendar",
            target: [
              "dimension",
              [
                "field",
                PEOPLE.BIRTH_DATE,
                {
                  "base-type": "type/Date",
                  "source-field": ORDERS.USER_ID,
                },
              ],
              { "stage-number": 0 },
            ],
            isForeign: true,
          },
          {
            sectionName: "User",
            name: "Created At",
            icon: "calendar",
            target: [
              "dimension",
              [
                "field",
                PEOPLE.CREATED_AT,
                {
                  "base-type": "type/DateTime",
                  "source-field": ORDERS.USER_ID,
                },
              ],
              { "stage-number": 0 },
            ],
            isForeign: true,
          },
        ]);
      });

      it("should return fields in nested query", () => {
        const card = structured({
          stages: [
            { source: { type: "table", id: PRODUCTS_ID } },
            {
              // second, empty, stage
            },
          ],
        });

        const options = getParameterMappingOptions(
          new Question(card, metadata),
          createMockParameter({ type: "date/single" }),
          card,
        );
        expect(options).toEqual([
          {
            sectionName: "Products",
            name: "Created At",
            icon: "calendar",
            target: [
              "dimension",
              ["field", PRODUCTS.CREATED_AT, { "base-type": "type/DateTime" }],
              { "stage-number": 0 },
            ],
            isForeign: false,
          },
          {
            sectionName: "Summaries",
            name: "Created At",
            icon: "calendar",
            target: [
              "dimension",
              ["field", "CREATED_AT", { "base-type": "type/DateTime" }],
              { "stage-number": 1 },
            ],
            isForeign: false,
          },
        ]);
      });
    });

    describe("structured query with custom columns", () => {
      function getOptionNames(card: Card, parameter: Parameter) {
        return getParameterMappingOptions(
          new Question(card, metadata),
          parameter,
          card,
        ).map((option) => option.name);
      }

      const aggregatedStage: TestQuerySpec["stages"][0] = {
        source: { type: "table", id: PRODUCTS_ID },
        aggregations: [
          { type: "operator", operator: "count", args: [] },
          {
            type: "operator",
            operator: "sum",
            args: [{ type: "column", name: "PRICE" }],
          },
        ],
        breakouts: [{ type: "column", name: "CATEGORY" }],
      };

      const mathExpression = {
        type: "operator",
        operator: "+",
        args: [
          { type: "literal", value: 1 },
          { type: "literal", value: 1 },
        ],
      } as const;

      it("should offer a custom column for a number parameter (metabase#18747)", () => {
        const card = structured({
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              expressions: [
                {
                  name: "Quantity_2",
                  value: { type: "column", name: "QUANTITY" },
                },
              ],
            },
          ],
        });
        const parameter = createMockParameter({ type: "number/=" });

        expect(getOptionNames(card, parameter)).toContain("Quantity_2");
      });

      it("should offer the source table's date columns when a custom column follows an aggregation (metabase#19744)", () => {
        const card = structured({
          stages: [
            aggregatedStage,
            { expressions: [{ name: "Math", value: mathExpression }] },
          ],
        });
        const parameter = createMockParameter({ type: "date/all-options" });

        expect(getOptionNames(card, parameter)).toContain("Created At");
      });

      it("should offer the source table's date columns once the custom columns after an aggregation are removed (metabase#19745)", () => {
        const query = Lib.createTestQuery(provider, {
          stages: [
            aggregatedStage,
            {
              expressions: [{ name: "Custom Column", value: mathExpression }],
              fields: [
                { type: "column", name: "CATEGORY" },
                { type: "column", name: "sum" },
                { type: "column", name: "Custom Column" },
              ],
            },
          ],
        });
        const queryWithoutExpressions = Lib.expressions(query, 1).reduce(
          (query, expression) => Lib.removeClause(query, 1, expression),
          query,
        );
        expect(Lib.expressions(queryWithoutExpressions, 1)).toHaveLength(0);

        const card = createMockCard({
          dataset_query: Lib.toJsQuery(queryWithoutExpressions),
        });
        const parameter = createMockParameter({ type: "date/month-year" });

        expect(getOptionNames(card, parameter)).toContain("Created At");
      });

      it("should offer the aggregation stage's date breakout for a time grouping parameter when a custom column follows it (metabase#87087)", () => {
        const card = structured({
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [
                { type: "operator", operator: "count", args: [] },
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "TOTAL" }],
                },
              ],
              breakouts: [
                { type: "column", name: "CREATED_AT", unit: "month" },
              ],
            },
            {
              expressions: [
                {
                  name: "Average Total",
                  value: {
                    type: "operator",
                    operator: "/",
                    args: [
                      { type: "column", name: "sum" },
                      { type: "column", name: "count" },
                    ],
                  },
                },
              ],
            },
          ],
        });
        const parameter = createMockParameter({ type: "temporal-unit" });
        const options = getParameterMappingOptions(
          new Question(card, metadata),
          parameter,
          card,
        );

        expect(options).toEqual([
          expect.objectContaining({
            name: "Created At: Month",
            target: [
              "dimension",
              [
                "field",
                ORDERS.CREATED_AT,
                expect.objectContaining({ "temporal-unit": "month" }),
              ],
              { "stage-number": 0 },
            ],
          }),
        ]);
      });
    });

    describe("native query", () => {
      it("should return variables for non-dimension template-tags", () => {
        const card = native({
          query: "select * from ORDERS where CREATED_AT = {{created}}",
          templateTags: {
            created: {
              type: "date",
              name: "created",
            },
          },
        });
        const options = getParameterMappingOptions(
          new Question(card, metadata),
          createMockParameter({ type: "date/single" }),
          card,
        );
        expect(options).toEqual([
          {
            name: "Created",
            icon: "calendar",
            target: ["variable", ["template-tag", "created"]],
            isForeign: false,
          },
        ]);
      });
    });

    it("should return dimensions for dimension template-tags", () => {
      const card = native({
        query: "select * from ORDERS where CREATED_AT = {{created}}",
        templateTags: {
          created: {
            type: "dimension",
            name: "created",
            "field-id": ORDERS.CREATED_AT,
          },
        },
      });
      const options = getParameterMappingOptions(
        new Question(card, metadata),
        createMockParameter({ type: "date/single" }),
        card,
      );
      expect(options).toEqual([
        {
          name: "Created",
          icon: "calendar",
          target: [
            "dimension",
            ["template-tag", "created"],
            { "stage-number": 0 },
          ],
          isForeign: false,
        },
      ]);
    });
  });

  describe("iframe dashcard", () => {
    const createIframeDashcard = (iframeContent: string) =>
      createMockDashboardCard({
        visualization_settings: {
          virtual_card: createMockVirtualCard({
            display: "iframe",
          }),
          iframe: iframeContent,
        },
      });

    const getIframeOptions = (iframeContent: string) =>
      getParameterMappingOptions(
        undefined,
        null,
        createMockVirtualCard({ display: "iframe" }),
        createIframeDashcard(iframeContent),
      );

    const expectedTagOptions = (tags: string[]) =>
      tags.map((tag) => ({
        name: tag,
        icon: "string",
        isForeign: false,
        target: ["text-tag", tag],
      }));

    it("should return tag options from iframe src URL", () => {
      const options = getIframeOptions(
        "https://example.com/embed/{{foo}}/{{bar}}",
      );
      expect(options).toEqual(expectedTagOptions(["foo", "bar"]));
    });

    it("should return tag options from iframe HTML", () => {
      const options = getIframeOptions(
        '<iframe src="https://example.com/embed/{{foo}}/{{bar}}"></iframe>',
      );
      expect(options).toEqual(expectedTagOptions(["foo", "bar"]));
    });

    it("should return empty array for iframe without template tags", () => {
      const options = getIframeOptions("https://example.com/embed");
      expect(options).toEqual([]);
    });

    it("should return empty array if iframe src is invalid", () => {
      const options = getIframeOptions("not-a-valid-url");
      expect(options).toEqual([]);
    });

    it("should ignore template tags in non-src attributes", () => {
      const options = getIframeOptions(
        '<iframe src="https://example.com/embed/{{foo}}" allow="{{bar}}" allowfullscreen="{{baz}}"></iframe>',
      );
      expect(options).toEqual(expectedTagOptions(["foo"]));
    });
  });

  describe("link dashcard", () => {
    const createLinkDashcard = (linkUrl?: string) =>
      createMockDashboardCard({
        visualization_settings: {
          virtual_card: createMockVirtualCard({
            display: "link",
          }),
          link: {
            url: linkUrl,
          },
        },
      });

    const getLinkOptions = (linkUrl?: string) =>
      getParameterMappingOptions(
        undefined,
        null,
        createMockVirtualCard({ display: "link" }),
        createLinkDashcard(linkUrl),
      );

    const expectedTagOptions = (tags: string[]) =>
      tags.map(
        (tag): ParameterMappingOption => ({
          name: tag,
          icon: "string",
          isForeign: false,
          target: ["text-tag", tag],
        }),
      );

    it("should return tag options from link URL", () => {
      const options = getLinkOptions("https://example.com/{{foo}}/{{bar}}");
      expect(options).toEqual(expectedTagOptions(["foo", "bar"]));
    });

    it("should return empty array for link without template tags", () => {
      const options = getLinkOptions("https://example.com/page");
      expect(options).toEqual([]);
    });

    it("should return empty array if link URL is undefined", () => {
      const options = getLinkOptions(undefined);
      expect(options).toEqual([]);
    });
  });

  describe.each(["text", "heading"] as const)("%s dashcard", (display) => {
    const getTextOptions = (text: string) =>
      getParameterMappingOptions(
        undefined,
        null,
        createMockVirtualCard({ display }),
        createMockDashboardCard({
          visualization_settings: {
            virtual_card: createMockVirtualCard({ display }),
            text,
          },
        }),
      );

    it("should return tag options from the card text", () => {
      expect(getTextOptions("Variable: {{foo}}")).toEqual([
        {
          name: "foo",
          icon: "string",
          isForeign: false,
          target: ["text-tag", "foo"],
        },
      ]);
    });

    it("should return empty array for text without template tags", () => {
      expect(getTextOptions("Variable: foo")).toEqual([]);
    });
  });

  describe("parameterDashcard filtering", () => {
    it("should return empty array when parameterDashcard is from a different tab", () => {
      const card = structured({
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      });
      const question = new Question(card, metadata);
      const dashcard = createMockDashboardCard({ dashboard_tab_id: 1 });
      const parameterDashcard = createMockDashboardCard({
        dashboard_tab_id: 2,
      });

      const options = getParameterMappingOptions(
        question,
        createMockParameter({ type: "date/single" }),
        card,
        dashcard,
        parameterDashcard,
      );

      expect(options).toEqual([]);
    });

    it("should return normal options when parameterDashcard is on same tab", () => {
      const card = structured({
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      });
      const question = new Question(card, metadata);
      const dashcard = createMockDashboardCard({ dashboard_tab_id: 1 });
      const parameterDashcard = createMockDashboardCard({
        dashboard_tab_id: 1,
      });

      const options = getParameterMappingOptions(
        question,
        createMockParameter({ type: "date/single" }),
        card,
        dashcard,
        parameterDashcard,
      );

      expect(options.length).toBeGreaterThan(0);
    });

    it("should return empty array when inline parameter on question card tries to map to different card", () => {
      const card = structured({
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      });
      const question = new Question(card, metadata);
      const dashcard = createMockDashboardCard({
        id: 1,
        dashboard_tab_id: 1,
        card_id: 123,
      });
      const parameterDashcard = createMockDashboardCard({
        id: 2,
        dashboard_tab_id: 1,
        card_id: 456,
      });

      const options = getParameterMappingOptions(
        question,
        createMockParameter({ type: "date/single" }),
        card,
        dashcard,
        parameterDashcard,
      );

      expect(options).toEqual([]);
    });

    it("should return normal options when inline parameter on question card maps to its own card", () => {
      const card = structured({
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      });
      const question = new Question(card, metadata);
      const dashcard = createMockDashboardCard({
        id: 1,
        dashboard_tab_id: 1,
        card_id: 123,
      });
      const parameterDashcard = createMockDashboardCard({
        id: 1,
        dashboard_tab_id: 1,
        card_id: 123,
      });

      const options = getParameterMappingOptions(
        question,
        createMockParameter({ type: "date/single" }),
        card,
        dashcard,
        parameterDashcard,
      );

      expect(options.length).toBeGreaterThan(0);
    });

    it("should return options when inline parameter on question card has existing connection to different card", () => {
      const card = structured({
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      });
      card.id = 123;
      const question = new Question(card, metadata);
      const parameterId = "param123";
      const parameter = createMockParameter({
        id: parameterId,
        type: "date/single",
      });
      const dashcard = createMockDashboardCard({
        id: 1,
        dashboard_tab_id: 1,
        card_id: 123,
        parameter_mappings: [
          {
            parameter_id: parameterId,
            card_id: 123,
            target: ["dimension", ["field", ORDERS.CREATED_AT, null]],
          },
        ],
      });
      const parameterDashcard = createMockDashboardCard({
        id: 2,
        dashboard_tab_id: 1,
        card_id: 456,
      });

      const options = getParameterMappingOptions(
        question,
        parameter,
        card,
        dashcard,
        parameterDashcard,
      );

      // Should return options to allow users to see and potentially disconnect existing connections
      expect(options.length).toBeGreaterThan(0);
    });
  });

  describe("includeSensitiveFields option", () => {
    const sensitiveFieldId = 9999;
    const database = createSampleDatabase();
    const ordersTable = createOrdersTable({
      fields: [
        ...(createOrdersTable().fields ?? []),
        createMockField({
          id: sensitiveFieldId,
          table_id: ORDERS_ID,
          name: "SECRET_FIELD",
          display_name: "Secret Field",
          base_type: "type/Text",
          semantic_type: null,
          visibility_type: "sensitive",
        }),
      ],
    });
    database.tables = database.tables?.map((t) =>
      t.id === ORDERS_ID ? ordersTable : t,
    );

    const metadata = createMockMetadata({ databases: [database] }, undefined, {
      includeSensitiveFields: true,
    });
    const card = structured({
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    });
    const question = new Question(card, metadata);

    it("should exclude sensitive fields by default", () => {
      const options = getParameterMappingOptions(
        question,
        createMockParameter({ type: "string/=" }),
        card,
      );

      const sensitiveOption = options.find(
        (opt) => opt.name === "Secret Field",
      );
      expect(sensitiveOption).toBeUndefined();
    });

    it("should include sensitive fields when includeSensitiveFields is true", () => {
      const options = getParameterMappingOptions(
        question,
        createMockParameter({ type: "string/=" }),
        card,
        null,
        null,
        { includeSensitiveFields: true },
      );

      const sensitiveOption = options.find(
        (opt) => opt.name === "Secret Field",
      );
      expect(sensitiveOption).toBeDefined();
      expect(sensitiveOption?.name).toBe("Secret Field");
    });
  });
});

describe("getMappingOptionByTarget", () => {
  describe("virtual dashcard", () => {
    it("should find mapping option", () => {
      const mappingOption: ParameterMappingOption = {
        name: "param",
        icon: "string",
        isForeign: false,
        target: ["text-tag", "param"],
      };
      const target: ParameterTarget = ["text-tag", "param"];

      expect(getMappingOptionByTarget([mappingOption], target)).toBe(
        mappingOption,
      );
    });

    it("should return undefined if option is not found", () => {
      const mappingOption: ParameterMappingOption = {
        name: "param",
        icon: "string",
        isForeign: false,
        target: ["text-tag", "param"],
      };
      const target: ParameterTarget = ["text-tag", "param2"];

      expect(getMappingOptionByTarget([mappingOption], target)).toBe(undefined);
    });
  });

  describe("native dashcard", () => {
    it("should find mapping option", () => {
      const mappingOption: ParameterMappingOption = {
        name: "Source",
        icon: "string",
        isForeign: false,
        target: ["variable", ["template-tag", "source"]],
      };
      const target: ParameterTarget = ["variable", ["template-tag", "source"]];

      expect(getMappingOptionByTarget([mappingOption], target)).toBe(
        mappingOption,
      );
    });

    it("should return undefined if option is not found", () => {
      const mappingOption: ParameterMappingOption = {
        name: "Source",
        icon: "string",
        isForeign: false,
        target: ["variable", ["template-tag", "source"]],
      };
      const target: ParameterTarget = ["variable", ["template-tag", "source1"]];

      expect(getMappingOptionByTarget([mappingOption], target)).toBe(undefined);
    });
  });

  describe("structured dashcard", () => {
    const card = structured(DEFAULT_TEST_QUERY);
    const database = createSampleDatabase();
    const metadata = createMockMetadata({
      questions: [card],
      databases: [database],
    });

    const question = new Question(card, metadata);

    it("should find mapping option", () => {
      const mappingOption: ParameterMappingOption = {
        sectionName: "User",
        name: "Name",
        icon: "string",
        target: [
          "dimension",
          [
            "field",
            1,
            {
              "base-type": "type/Text",
            },
          ],
        ],
        isForeign: true,
      };

      const target: ParameterTarget = [
        "dimension",
        [
          "field",
          1,
          {
            "base-type": "type/Text",
          },
        ],
      ];

      expect(getMappingOptionByTarget([mappingOption], target, question)).toBe(
        mappingOption,
      );
    });

    it("should not confuse columns from different stages", () => {
      const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            breakouts: [
              {
                type: "column",
                name: "CREATED_AT",
                unit: "month",
              },
            ],
          },
          {},
        ],
      });
      const question = Question.create({ metadata: SAMPLE_METADATA }).setQuery(
        query,
      );

      const mappingOptions: ParameterMappingOption[] = [
        {
          sectionName: "Order",
          name: "Created At",
          icon: "calendar",
          target: [
            "dimension",
            ["field", "CREATED_AT", { "base-type": "type/DateTime" }],
            { "stage-number": 0 },
          ],
        },
        {
          sectionName: "Order",
          name: "Created At",
          icon: "calendar",
          target: [
            "dimension",
            ["field", "CREATED_AT", { "base-type": "type/DateTime" }],
            { "stage-number": 1 },
          ],
        },
      ];

      const target: ParameterTarget = [
        "dimension",
        ["field", "CREATED_AT", { "base-type": "type/Text" }],
        { "stage-number": 1 },
      ];

      expect(getMappingOptionByTarget(mappingOptions, target, question)).toBe(
        mappingOptions[1],
      );
    });

    it("should ignore targets with invalid stage index", () => {
      const mappingOptions: ParameterMappingOption[] = [
        {
          sectionName: "Order",
          name: "Created At",
          icon: "calendar",
          target: [
            "dimension",
            ["field", "CREATED_AT", { "base-type": "type/DateTime" }],
            { "stage-number": 0 },
          ],
        },
      ];

      const target: ParameterTarget = [
        "dimension",
        ["field", "CREATED_AT", { "base-type": "type/Text" }],
        { "stage-number": 1 },
      ];

      expect(
        getMappingOptionByTarget(mappingOptions, target, question),
      ).toBeUndefined();
    });

    it("should return undefined if option is not found", () => {
      const card = structured(DEFAULT_TEST_QUERY);
      const database = createSampleDatabase();
      const metadata = createMockMetadata({
        questions: [card],
        databases: [database],
      });

      const question = new Question(card, metadata);

      const mappingOption: ParameterMappingOption = {
        sectionName: "User",
        name: "Name",
        icon: "string",
        target: [
          "dimension",
          [
            "field",
            1,
            {
              "base-type": "type/Text",
            },
          ],
        ],
        isForeign: true,
      };

      const target: ParameterTarget = [
        "dimension",
        [
          "field",
          2,
          {
            "base-type": "type/Text",
          },
        ],
      ];

      expect(getMappingOptionByTarget([mappingOption], target, question)).toBe(
        undefined,
      );
    });
  });
});
