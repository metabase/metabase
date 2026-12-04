import { defineAction } from "embedding-sdk-package/hooks/public/use-action/define-action";

import { mockDataAppAction, mockDataAppActionError } from "../data-app-actions";

const ORDERS_TABLE = {
  type: "table",
  id: 1,
  fields: {
    id: {
      type: "column",
      fieldId: 100,
      tableId: 1,
      name: "ID",
      slug: "id",
      jsType: "number",
    },
    status: {
      type: "column",
      fieldId: 101,
      tableId: 1,
      name: "STATUS",
      slug: "status",
      jsType: "string",
    },
  },
} as const;

const CREATE_ORDER = defineAction({
  entityId: "createOrderEntity",
  kind: "row/create",
  table: ORDERS_TABLE,
});

const UPDATE_ORDER = defineAction({
  entityId: "updateOrderEntity",
  kind: "row/update",
  table: ORDERS_TABLE,
});

const createOrder = mockDataAppAction(CREATE_ORDER, {
  "created-row": { id: 1 },
});

// @ts-expect-error `status` is `string | null | undefined`, not a number
export const status: number | undefined =
  createOrder.lastCall()?.parameters.status;

// @ts-expect-error a table create returns `created-row`, not `rows-updated`
mockDataAppAction(CREATE_ORDER, { "rows-updated": 1 });

// @ts-expect-error `note` is not a column of the action's table
mockDataAppActionError(CREATE_ORDER, { errors: { note: "Too long" } });

mockDataAppAction(UPDATE_ORDER, { "rows-updated": 1 });

// @ts-expect-error a table update returns a count of rows
mockDataAppAction(UPDATE_ORDER, { "rows-updated": [1] });

// The data app schema's entry for an HTTP action, as the schema generator writes it.
const LINEAR_PROJECTS = {
  type: "http-action",
  entityId: "linearProjects0000001",
  name: "linearProjects",
  parameters: {
    first: { type: "integer", jsType: "number", required: true },
    after: { type: "string", jsType: "string" },
  },
  result: {
    end_cursor: { type: "string", jsType: "string" },
    status: { type: "enum", jsType: "string", values: ["active", "done"] },
  },
  cache: { ttlSeconds: 300 },
} as const;

const linearProjects = mockDataAppAction(LINEAR_PROJECTS, {
  end_cursor: "c-1",
  status: "active",
});

export const after: string | undefined =
  linearProjects.lastCall()?.parameters.after;

// @ts-expect-error `first` is a number
export const first: string | undefined =
  linearProjects.lastCall()?.parameters.first;

mockDataAppAction(LINEAR_PROJECTS, (parameters) => ({
  end_cursor: parameters.after ?? "c-0",
}));

// @ts-expect-error `status` is one of the enum's values
mockDataAppAction(LINEAR_PROJECTS, { status: "archived" });

// @ts-expect-error the result has only the declared fields
mockDataAppAction(LINEAR_PROJECTS, { cursor: "c-1" });

// @ts-expect-error a page's result has only the declared fields
mockDataAppAction(LINEAR_PROJECTS, () => ({ cursor: "c-1" }));

mockDataAppActionError(LINEAR_PROJECTS, {
  status: 429,
  errorCode: "too-many-requests",
  upstreamStatus: 429,
  retryAfter: 60,
});

// @ts-expect-error `retryAfter` is in seconds, a number
mockDataAppActionError(LINEAR_PROJECTS, { retryAfter: "60" });
