import {
  createMockChannel,
  createMockChannelDetails,
  createMockChannelUsageInfo,
} from "metabase-types/api/mocks/channel";

import type { WebhookFormProps } from "./WebhookForm";
import { buildAuthInfo, channelToForm, getDeleteWebhookMessage } from "./utils";

const MockWebhookForm = (
  opts: Partial<WebhookFormProps> & Pick<WebhookFormProps, "fe-form-type">,
): WebhookFormProps => ({
  url: "metabase.com",
  name: "test",
  description: "desc",
  "auth-method": "header",
  ...opts,
});

describe("Notification Utils", () => {
  describe("buildAuthInfo", () => {
    it("should handle basic auth forms", () => {
      const authInfo = buildAuthInfo(
        MockWebhookForm({
          "fe-form-type": "basic",
          "auth-username": "user",
          "auth-password": "pass",
        }),
      );
      expect(authInfo).toHaveProperty(
        "Authorization",
        `Basic ${btoa("user:pass")}`,
      );
    });

    it("should handle bearer auth forms", () => {
      const authInfo = buildAuthInfo(
        MockWebhookForm({
          "fe-form-type": "bearer",
          "auth-info-value": "MyToken",
        }),
      );
      expect(authInfo).toHaveProperty("Authorization", "Bearer MyToken");
    });

    it("should handle api-key forms", () => {
      const authInfo = buildAuthInfo(
        MockWebhookForm({
          "fe-form-type": "api-key",
          "auth-info-key": "key",
          "auth-info-value": "token",
        }),
      );
      expect(authInfo).toHaveProperty("key", "token");
    });
  });

  describe("channelToForm", () => {
    it("should handle basic form type", () => {
      const formProps = channelToForm(
        createMockChannel({
          details: createMockChannelDetails({
            "fe-form-type": "basic",
            "auth-info": { Authorization: `Basic ${btoa("user:pass")}` },
          }),
        }),
      );
      expect(formProps).toHaveProperty("auth-username", "user");
      expect(formProps).toHaveProperty("auth-password", "pass");
    });

    it("should handle bearer form type", () => {
      const formProps = channelToForm(
        createMockChannel({
          details: createMockChannelDetails({
            "fe-form-type": "bearer",
            "auth-info": { Authorization: `Bearer MyToken` },
          }),
        }),
      );
      expect(formProps).toHaveProperty("auth-info-value", "MyToken");
    });

    it("should handle api-key form type", () => {
      const formProps = channelToForm(
        createMockChannel({
          details: createMockChannelDetails({
            "fe-form-type": "api-key",
            "auth-info": { "x-auth-token": "NobodyWillGuessThis" },
          }),
        }),
      );
      expect(formProps).toHaveProperty(
        "auth-info-value",
        "NobodyWillGuessThis",
      );
      expect(formProps).toHaveProperty("auth-info-key", "x-auth-token");
    });
  });

  describe("getDeleteWebhookMessage", () => {
    it("should say what happens in general when the counts are missing", () => {
      expect(getDeleteWebhookMessage(undefined)).toBe(
        "Alerts and dashboard subscriptions that send only to this webhook will stop. You can't undo this.",
      );
    });

    it("should say that nothing sends to the webhook", () => {
      expect(getDeleteWebhookMessage(createMockChannelUsageInfo({}))).toBe(
        "No alerts or dashboard subscriptions send to this webhook. You can't undo this.",
      );
    });

    it("should name the alerts that lose the webhook when none of them stops", () => {
      expect(
        getDeleteWebhookMessage(
          createMockChannelUsageInfo({ notifications: 1 }),
        ),
      ).toBe("This webhook will be removed from 1 alert. You can't undo this.");
    });

    it("should name the alerts that stop", () => {
      expect(
        getDeleteWebhookMessage(
          createMockChannelUsageInfo({
            notifications: 3,
            notifications_with_no_other_destination: 2,
          }),
        ),
      ).toBe(
        "This webhook will be removed from 3 alerts. 2 alerts have no other destination and will stop. You can't undo this.",
      );
      expect(
        getDeleteWebhookMessage(
          createMockChannelUsageInfo({
            notifications: 1,
            notifications_with_no_other_destination: 1,
          }),
        ),
      ).toBe(
        "This webhook will be removed from 1 alert. 1 alert has no other destination and will stop. You can't undo this.",
      );
    });

    it("should name the dashboard subscriptions that send to the webhook", () => {
      expect(
        getDeleteWebhookMessage(
          createMockChannelUsageInfo({ dashboard_subscriptions: 1 }),
        ),
      ).toBe(
        "1 dashboard subscription sends to this webhook. It will stop if it has no other destination. You can't undo this.",
      );
      expect(
        getDeleteWebhookMessage(
          createMockChannelUsageInfo({
            notifications: 2,
            dashboard_subscriptions: 3,
          }),
        ),
      ).toBe(
        "This webhook will be removed from 2 alerts. 3 dashboard subscriptions send to this webhook. Those with no other destination will stop. You can't undo this.",
      );
    });
  });
});
