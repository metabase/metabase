---
title: Test components that use the modular embedding SDK
summary: Unit test React components that use the modular embedding SDK without connecting to a Metabase. Replace SDK components with your own, and set the signed-in person.
---

# Test components that use the modular embedding SDK

{% include plans-blockquote.html feature="Modular embedding SDK" sdk=true convert_pro_link_to_embedding=true %}

To unit test your React components without connecting to a Metabase, wrap them in `MetabaseTestProvider`. The provider swaps the SDK for a mock, so your tests check your own code: which question you show, what you pass to it, and what happens when someone interacts with it.

`MetabaseTestProvider` is in `@metabase/embedding-sdk-react/testing`, starting with version 0.65.3 of the SDK.

## Wrap your component in MetabaseTestProvider

Say you have a page that greets the person who's signed in, and shows them a question:

```tsx
import { StaticQuestion, useCurrentUser } from "@metabase/embedding-sdk-react";

export function SalesPage() {
  const user = useCurrentUser();

  return (
    <main>
      <h1>Sales for {user?.first_name}</h1>
      <StaticQuestion questionId={42} />
    </main>
  );
}
```

This test signs in a made-up person, and replaces the question with a paragraph that shows the question's ID. The test uses [Vitest](https://vitest.dev/), [Testing Library](https://testing-library.com/docs/react-testing-library/intro/), and the matchers from [jest-dom](https://github.com/testing-library/jest-dom):

```tsx
import {
  MetabaseTestProvider,
  createMockUser,
} from "@metabase/embedding-sdk-react/testing";
import { render, screen } from "@testing-library/react";
import { expect, it } from "vitest";

import { SalesPage } from "./SalesPage";

it("shows the sales question to the signed-in person", async () => {
  render(
    <MetabaseTestProvider
      user={createMockUser({ first_name: "Ada" })}
      StaticQuestion={({ questionId }) => <p>Question {questionId}</p>}
    >
      <SalesPage />
    </MetabaseTestProvider>,
  );

  expect(await screen.findByText("Sales for Ada")).toBeInTheDocument();
  expect(await screen.findByText("Question 42")).toBeInTheDocument();
});
```

To run this test, tell Vitest to use [jsdom](https://github.com/jsdom/jsdom) and a setup file. In `vitest.config.ts`:

```ts
import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
  },
});
```

The setup file, `src/test/setup.ts`, adds the jest-dom matchers, and removes the rendered components after each test:

```ts
import "@testing-library/jest-dom/vitest";
import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";

afterEach(cleanup);
```

Use `MetabaseTestProvider` in place of `MetabaseProvider`, not around it. If the component that you're testing renders `MetabaseProvider` itself, the test fails with `No mock for useInitData`. Move `MetabaseProvider` up to a parent component, and test the component below it.

Render only one `MetabaseTestProvider` at a time. If a test fails with `An SDK bundle is already installed`, either the test renders two providers, or the provider from an earlier test is still there because the setup file doesn't call `cleanup`.

## MetabaseTestProvider props

All props are optional.

| Prop                                                                     | What it sets                                                                                                                                                                                                          | Default                                                                                                             |
| ------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------- |
| An SDK component's name, like `StaticQuestion` or `InteractiveDashboard` | The component to render in place of the SDK component. The replacement gets the same props, so it can also call callbacks, like `onCreate`.                                                                           | Renders nothing, except that `StaticQuestion`, `InteractiveQuestion`, and `DateRangePopover` render their children. |
| `user`                                                                   | The person that `useCurrentUser` returns.                                                                                                                                                                             | `null`                                                                                                              |
| `loginStatus`                                                            | The status that `useMetabaseAuthStatus` returns, like `{ status: "loading" }`.                                                                                                                                        | `{ status: "success" }`                                                                                             |
| `applicationName`                                                        | The name that `useApplicationName` returns.                                                                                                                                                                           | `"Metabase"`                                                                                                        |
| `availableFonts`                                                         | The fonts that `useAvailableFonts` returns.                                                                                                                                                                           | `[]`                                                                                                                |
| `dataAppQueries`, `dataAppActions`                                       | Results for the questions and actions in a [data app](../../data-apps/build.md#test-the-app), which you create with `mockDataAppQuery` and `mockDataAppAction`. Your agent writes these mocks when it builds the app. | `[]`                                                                                                                |

You can replace these components: `CollectionBrowser`, `CreateDashboardModal`, `CreateQuestion`, `DateRangeCalendar`, `DateRangePopover`, `EditableDashboard`, `InteractiveDashboard`, `InteractiveQuestion`, `MetabotQuestion`, `StaticDashboard`, and `StaticQuestion`.

## Create mock data

These functions return an object with made-up values. Pass an object to override the values that your test checks, like `createMockDashboard({ name: "Q3 revenue" })`.

- `createMockUser`
- `createMockDashboard`
- `createMockQuestion`
- `createMockCollection`
- `createMockCollectionItem`

## What these tests don't cover

The mock doesn't load your questions or dashboards, check permissions, or sign anyone in. To check those, test your app against a Metabase.

In a [data app](../../data-apps/build.md#test-the-app), the mock gives `StaticQuestion` a card with an empty query. So a unit test can check the chart type and the visualization settings that your component passes, but not which question the chart shows. To check the question, use an end-to-end test.

`MetabaseTestProvider` also can't mock what these hooks return:

- `useMetabot` returns `null`.
- `useCreateDashboardApi` returns a `createDashboard` function that throws `No mock for createDashboard`.

## Further reading

- [Modular embedding SDK](./introduction.md)
- [Customize loading, error, and empty states](./loading-and-errors.md)
- [Test a data app](../../data-apps/build.md#test-the-app)
