import { formatResponsePath } from "./utils";

describe("formatResponsePath", () => {
  it.each<[(string | number)[], string]>([
    [["data", "id"], "data.id"],
    [["items", 0, "name"], "items[0].name"],
    [[0, "id"], "[0].id"],
    [["_links", "$ref"], "_links.$ref"],
    [["error", "detail.text"], "error['detail.text']"],
    [["error", "0"], "error['0']"],
    [["has space", "x-y"], "['has space']['x-y']"],
    [["it's"], "['it\\'s']"],
    [["back\\slash"], "['back\\\\slash']"],
    [[""], "['']"],
  ])("writes %j as %s", (keys, path) => {
    expect(formatResponsePath(keys)).toBe(path);
  });
});
