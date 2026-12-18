// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- the test fixtures the specs share
import { LINEAR_PROJECTS } from "embedding-sdk-bundle/test/mocks/http-action";
import { defineAction } from "embedding-sdk-package/hooks/public/use-action/define-action";

import {
  mockDataAppAction,
  mockDataAppActionError,
  mockDataAppActionNoAccess,
} from "../data-app-actions";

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

export const deniedFirst: number | undefined =
  mockDataAppActionNoAccess(LINEAR_PROJECTS).lastCall()?.parameters.first;

// @ts-expect-error only an HTTP action has a viewer who can't run it
mockDataAppActionNoAccess(CREATE_ORDER);
