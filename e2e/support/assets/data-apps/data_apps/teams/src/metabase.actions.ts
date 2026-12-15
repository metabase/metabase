// Generated from the app's YAML files. Do not edit: change those and generate this file again.
import { defineAction } from "@metabase/embedding-sdk-react/data-app";

export const addTeam = defineAction({
  entityId: "teamsAppAddTeam000001",
  kind: "row/create",
  parameters: {
    team_name: { jsType: "string", required: true },
    score: { jsType: "number", required: false },
    status: { jsType: "string", required: false },
    created_at: { jsType: "Date", required: false },
    updated_at: { jsType: "Date", required: false },
  },
});
