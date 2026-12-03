import { useLayoutEffect, useRef, useState } from "react";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import type { McpAppsFeedback } from "metabase-types/api";

import type {
  McpFeedbackAreaValues,
  McpFeedbackChoice,
} from "../McpFeedbackArea";
import { submitMcpFeedback } from "../api";

interface UseMcpFeedbackProps {
  instanceUrl: string;

  /** ID for the current MCP session */
  mcpSessionId: string;

  /** User prompt captured from construct_query */
  prompt: string | null;

  /** Ad-hoc query that is being shown, captured from construct_query */
  query: string | null;

  /** Purpose-bound MCP UI credential for feedback requests */
  uiCredential: string;
}

export function useMcpFeedback({
  instanceUrl,
  mcpSessionId,
  prompt,
  query,
  uiCredential,
}: UseMcpFeedbackProps) {
  const [selectedFeedback, setSelectedFeedback] =
    useState<McpFeedbackChoice | null>(null);

  const [submittedFeedback, setSubmittedFeedback] =
    useState<McpFeedbackChoice | null>(null);

  const [isSubmittingFeedback, setIsSubmittingFeedback] = useState(false);

  const [sendToast] = useToast();

  const feedbackContextRef = useRef<symbol>(undefined);

  useLayoutEffect(() => {
    feedbackContextRef.current = Symbol();
    setSubmittedFeedback(null);
    setSelectedFeedback(null);
    setIsSubmittingFeedback(false);
    return () => {
      feedbackContextRef.current = undefined;
    };
  }, [instanceUrl, mcpSessionId, prompt, query]);

  const handleFeedbackSubmit = async (values: McpFeedbackAreaValues) => {
    const context = feedbackContextRef.current;
    if (selectedFeedback == null || context === undefined) {
      return;
    }

    const positive = selectedFeedback === "positive";

    const payload: McpAppsFeedback = {
      feedback: {
        positive,
        issue_type: values.issue_type || undefined,
        freeform_feedback: values.freeform_feedback || undefined,
      },
      conversation_data: { source: "mcp", prompt, query },
    };

    try {
      setIsSubmittingFeedback(true);

      await submitMcpFeedback({
        instanceUrl,
        uiCredential,
        mcpSessionId,
        payload,
      });

      if (feedbackContextRef.current === context) {
        sendToast({ icon: "check", message: t`Feedback submitted` });

        setSubmittedFeedback(selectedFeedback);
        setSelectedFeedback(null);
      }
    } catch {
      if (feedbackContextRef.current === context) {
        sendToast({
          variant: "negative",
          message: t`Failed to submit feedback`,
        });
      }
    } finally {
      if (feedbackContextRef.current === context) {
        setIsSubmittingFeedback(false);
      }
    }
  };

  return {
    isSubmittingFeedback,
    selectedFeedback,
    submittedFeedback,
    setSelectedFeedback,
    handleFeedbackSubmit,
  };
}
