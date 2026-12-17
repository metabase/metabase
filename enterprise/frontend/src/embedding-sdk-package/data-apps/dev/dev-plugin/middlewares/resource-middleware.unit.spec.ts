import type { Connect } from "vite";

import { readRepositoryResource } from "../repository-resource";

import { getResourceMiddleware } from "./resource-middleware";

jest.mock("../repository-resource", () => ({
  readRepositoryResource: jest.fn(),
}));

const mockedReadRepositoryResource = jest.mocked(readRepositoryResource);

const COLLECTIONS_PATH = "/repo/collections";
const APP_COLLECTION = "appCollection00000001";
const ENTITY_ID = "teamListQuestion00001";
const QUESTION = {
  name: "Team list",
  entity_id: ENTITY_ID,
  collection_id: APP_COLLECTION,
  "serdes/meta": [{ model: "Card" }],
};
const SHARED_ACTION_ID = "sharedAction000000001";
const SHARED_ACTION = {
  name: "requestDiscount",
  entity_id: SHARED_ACTION_ID,
  collection_id: "dataActionsFolder0001",
  type: "http_action",
  "serdes/meta": [{ model: "Action" }],
};
const SCOPE = {
  collection: APP_COLLECTION,
  allowedActionIds: [SHARED_ACTION_ID],
};

const setup = (url = `/__data-app/resource/${ENTITY_ID}`) => {
  const res = { statusCode: 0, setHeader: jest.fn(), end: jest.fn() };
  const next = jest.fn();

  getResourceMiddleware(COLLECTIONS_PATH, () => SCOPE)(
    // The middleware reads only the URL of the request.
    { url } as Connect.IncomingMessage,
    // The middleware only sets the status and headers and ends the response.
    res as unknown as Parameters<Connect.NextHandleFunction>[1],
    next,
  );

  return { res, next };
};

describe("getResourceMiddleware", () => {
  afterEach(() => jest.resetAllMocks());

  it("serves the file with the entity ID as JSON", () => {
    mockedReadRepositoryResource.mockReturnValue(QUESTION);

    const { res, next } = setup();

    expect(mockedReadRepositoryResource).toHaveBeenCalledWith(
      COLLECTIONS_PATH,
      ENTITY_ID,
    );
    expect(res.statusCode).toBe(200);
    expect(res.setHeader).toHaveBeenCalledWith(
      "Content-Type",
      "application/json",
    );
    expect(res.end).toHaveBeenCalledWith(JSON.stringify(QUESTION));
    expect(next).not.toHaveBeenCalled();
  });

  it("serves a question outside the app's collection, whose query the instance checks as it runs it", () => {
    const question = {
      ...QUESTION,
      entity_id: "otherQuestion00000001",
      collection_id: undefined,
    };
    mockedReadRepositoryResource.mockReturnValue(question);

    const { res } = setup(`/__data-app/resource/${question.entity_id}`);

    expect(res.statusCode).toBe(200);
    expect(res.end).toHaveBeenCalledWith(JSON.stringify(question));
  });

  it("serves an action in a data actions folder that the app lists", () => {
    mockedReadRepositoryResource.mockReturnValue(SHARED_ACTION);

    const { res } = setup(`/__data-app/resource/${SHARED_ACTION_ID}`);

    expect(res.statusCode).toBe(200);
    expect(res.end).toHaveBeenCalledWith(JSON.stringify(SHARED_ACTION));
  });

  it.each([
    [
      "an action the app doesn't list",
      { ...SHARED_ACTION, entity_id: "otherAction0000000001" },
    ],
    [
      "another app's action",
      {
        ...SHARED_ACTION,
        entity_id: "otherAppAction0000001",
        collection_id: "otherApp000000000001",
      },
    ],
  ])("refuses %s", (_case, resource) => {
    mockedReadRepositoryResource.mockReturnValue(resource);

    const { res } = setup(`/__data-app/resource/${resource.entity_id}`);

    expect(res.statusCode).toBe(403);
    expect(res.setHeader).toHaveBeenCalledWith(
      "Content-Type",
      "application/json",
    );
    expect(res.end).toHaveBeenCalledWith(
      JSON.stringify({
        message: `The app neither holds nor lists ${resource.entity_id}.`,
        "error-code": "not-allowed",
      }),
    );
  });

  it("answers that no file has the entity ID", () => {
    const { res } = setup();

    expect(res.statusCode).toBe(404);
    expect(res.end).toHaveBeenCalledWith(
      `No YAML file in ${COLLECTIONS_PATH} has the entity_id ${ENTITY_ID}.`,
    );
  });

  it("answers with the reason when it can't read the file", () => {
    mockedReadRepositoryResource.mockImplementation(() => {
      throw new Error("Could not parse team_list.yaml");
    });

    const { res } = setup();

    expect(res.statusCode).toBe(500);
    expect(res.end).toHaveBeenCalledWith("Could not parse team_list.yaml");
  });

  it.each([
    "/src/index.tsx",
    "/__data-app/resource/",
    "/__data-app/resource/..%2Fdata_app__orders%2Fteam_list.yaml",
  ])("leaves %s for the next middleware", (url) => {
    const { res, next } = setup(url);

    expect(next).toHaveBeenCalledTimes(1);
    expect(res.end).not.toHaveBeenCalled();
  });
});
