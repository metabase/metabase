import type { Connect } from "vite";

import { readRepositoryResource } from "../repository-resource";

import { getResourceMiddleware } from "./resource-middleware";

jest.mock("../repository-resource", () => ({
  readRepositoryResource: jest.fn(),
}));

const mockedReadRepositoryResource = jest.mocked(readRepositoryResource);

const RESOURCES_PATH = "/repo/collections/data_apps/data_app__teams";
const ENTITY_ID = "teamListQuestion00001";
const QUESTION = { name: "Team list", entity_id: ENTITY_ID };

const setup = (url = `/__data-app/resources/${ENTITY_ID}`) => {
  const res = { statusCode: 0, setHeader: jest.fn(), end: jest.fn() };
  const next = jest.fn();

  getResourceMiddleware(RESOURCES_PATH)(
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
      RESOURCES_PATH,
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

  it("answers that no file has the entity ID", () => {
    const { res } = setup();

    expect(res.statusCode).toBe(404);
    expect(res.end).toHaveBeenCalledWith(
      `No YAML file in ${RESOURCES_PATH} has the entity_id ${ENTITY_ID}.`,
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
    "/__data-app/resources/",
    "/__data-app/resources/..%2Fdata_app__orders%2Fteam_list.yaml",
  ])("leaves %s for the next middleware", (url) => {
    const { res, next } = setup(url);

    expect(next).toHaveBeenCalledTimes(1);
    expect(res.end).not.toHaveBeenCalled();
  });
});
