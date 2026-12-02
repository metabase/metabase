import { getPreviewToken } from "./get-preview-token";

describe("getPreviewToken", () => {
  it.each(["question", "dashboard"] as const)(
    "creates an unsecured %s preview locally with Unicode parameters",
    (resourceType) => {
      const token = getPreviewToken(
        resourceType,
        1,
        { text: "日本語 😀" },
        { text: "locked" },
      );
      const [header, payload, signature] = token.split(".");
      expect(JSON.parse(atob(header))).toEqual({ alg: "none" });
      const claims: unknown = JSON.parse(
        Buffer.from(payload, "base64url").toString("utf8"),
      );
      expect(claims).toEqual({
        resource: { [resourceType]: 1 },
        params: { text: "日本語 😀" },
        _embedding_params: { text: "locked" },
      });
      expect(signature).toBe("");
    },
  );
});
