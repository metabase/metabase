import { SAMPLE_DB_TABLES, USER_GROUPS } from "e2e/support/cypress_data";
import type {
  CardId,
  CopySandboxQuestionsResponse,
  GroupId,
  ParameterTarget,
  Table,
  TableId,
} from "metabase-types/api";

const { STATIC_ORDERS_ID } = SAMPLE_DB_TABLES;

const { COLLECTION_GROUP } = USER_GROUPS;

type SandboxTableOptions = {
  /** A saved question whose query, copied, becomes the sandbox's query. */
  source_question_id?: CardId;
  group_id?: GroupId;
  table_id?: TableId;
  attribute_remappings?: Record<string, ParameterTarget>;
};

declare global {
  namespace Cypress {
    interface Chainable {
      sandboxTable(props: SandboxTableOptions): void;
    }
  }
}

Cypress.Commands.add(
  "sandboxTable",
  ({
    attribute_remappings = {},
    source_question_id,
    group_id = COLLECTION_GROUP,
    table_id = STATIC_ORDERS_ID,
  } = {}) => {
    // Extract the name of the table, as well as `schema` and `db_id` that we'll need later on for `cy.updatePermissionsGraph()`
    cy.request("GET", "/api/table").then(
      ({ body: tables }: { body: Table[] }) => {
        const { name, schema, db_id } = tables.find(
          (table) => table.id === table_id,
        )!;
        const attr = Object.keys(attribute_remappings).join(", "); // Account for the possiblity of passing multiple user attributes

        cy.log(`Sandbox "${name}" table on "${attr}"`);
        // eslint-disable-next-line @typescript-eslint/ban-ts-comment
        // @ts-expect-error
        cy.updatePermissionsGraph({
          [group_id]: {
            [db_id]: {
              "view-data": {
                [schema]: {
                  [table_id]: "sandboxed",
                },
              },
              "create-queries": "query-builder",
            },
          },
        });
        if (source_question_id == null) {
          cy.request("POST", "/api/mt/gtap", {
            attribute_remappings,
            group_id,
            table_id,
          });
          return;
        }
        cy.request<CopySandboxQuestionsResponse>("POST", "/api/mt/gtap/copy", {
          card_ids: [source_question_id],
        }).then(({ body: { questions } }) => {
          cy.request("POST", "/api/mt/gtap", {
            attribute_remappings,
            query: questions[0].query,
            source_question_id,
            group_id,
            table_id,
          });
        });
      },
    );
  },
);
