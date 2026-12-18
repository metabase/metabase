import { scanPlaceholders } from "./utils";

describe("scanPlaceholders", () => {
  it("finds each parameter, secret and variable name once, in order", () => {
    expect(
      scanPlaceholders([
        "{{variables.crm_url}}/deals/{{params.deal_id}}[[?note={{ params.note }}]]",
        "Bearer {{secrets.crm_token}}",
        "{{params.deal_id}} by {{user.email}} as {{ request.id }}",
      ]),
    ).toEqual({
      params: ["deal_id", "note"],
      secrets: ["crm_token"],
      variables: ["crm_url"],
    });
  });

  it("ignores a placeholder that isn't closed", () => {
    expect(scanPlaceholders(["{{params.deal_id"])).toEqual({
      params: [],
      secrets: [],
      variables: [],
    });
  });
});
