import { defineAction } from "embedding-sdk-package/hooks/public/use-action/define-action";

import { mockDataAppAction, mockDataAppActionError } from "../data-app-actions";

const CREATE_ORDER = defineAction({
  entityId: "createOrderEntity",
  kind: "row/create",
  parameters: {
    status: { jsType: "string", required: true },
    note: { jsType: "string", required: false },
  },
});

const UPDATE_ORDER = defineAction({
  entityId: "updateOrderEntity",
  kind: "row/update",
  parameters: {
    id: { jsType: "number", required: true },
    status: { jsType: "string", required: false },
  },
});

const createOrder = mockDataAppAction(CREATE_ORDER, {
  "created-row": { id: 1 },
});

// @ts-expect-error `status` is `string | null`, not a number
export const status: number | undefined =
  createOrder.lastCall()?.parameters.status;

// @ts-expect-error `note` is optional, so it may be undefined
export const note: string | null = createOrder.lastCall()?.parameters.note;

// @ts-expect-error a table create returns `created-row`, not `rows-updated`
mockDataAppAction(CREATE_ORDER, { "rows-updated": 1 });

// @ts-expect-error `total` is not a parameter of the action
mockDataAppActionError(CREATE_ORDER, { errors: { total: "Too large" } });

mockDataAppAction(UPDATE_ORDER, { "rows-updated": 1 });

// @ts-expect-error a table update returns a count of rows
mockDataAppAction(UPDATE_ORDER, { "rows-updated": [1] });
