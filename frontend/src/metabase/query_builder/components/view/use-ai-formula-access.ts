import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import type { AiFormulaGeneratorAccess } from "metabase/querying/components/expressions/AiFormulaGenerator";
import { useSetting } from "metabase/settings";

export function useAiFormulaAccess(): AiFormulaGeneratorAccess {
  const { hasNlqAccess, isLoading } = useUserMetabotPermissions();
  // The mini model can have a different connection from Metabot.
  const isMiniModelConfigured = useSetting("llm-mini-model-configured?");
  if (isLoading) {
    return "loading";
  }
  return hasNlqAccess && isMiniModelConfigured ? "available" : "unavailable";
}
