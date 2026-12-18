import { fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";

import { testDataset } from "__support__/testDataset";
import { render, renderWithProviders, screen } from "__support__/ui";
import { DetailsTable } from "metabase/visualizations/components/ObjectDetail/ObjectDetailsTable";
import { registerJsxFormatting } from "metabase/visualizations/lib/register-jsx-formatting";
import { TYPE } from "metabase-lib/v1/types/constants";
import {
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

const objectDetailCard = {
  card: {
    display: "object",
  },
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "details",
        display_name: "Details",
        base_type: TYPE.SerializedJSON,
        semantic_type: TYPE.SerializedJSON,
        effective_type: TYPE.SerializedJSON,
      }),
    ],
    rows: [[JSON.stringify({ hey: "yo" })]],
  }),
};

const invalidObjectDetailCard = {
  card: {
    display: "object",
  },
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "details",
        display_name: "Details",
        base_type: TYPE.SerializedJSON,
        semantic_type: TYPE.SerializedJSON,
        effective_type: TYPE.SerializedJSON,
      }),
    ],
    rows: [["i am not json"]],
  }),
};

const objectDetailImageCard = {
  card: {
    display: "object",
  },
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "id",
        display_name: "ID",
        base_type: TYPE.Integer,
        semantic_type: TYPE.PK,
        effective_type: TYPE.Integer,
      }),
      createMockColumn({
        name: "image",
        display_name: "Image",
        base_type: TYPE.String,
        semantic_type: TYPE.ImageURL,
        effective_type: TYPE.String,
      }),
      createMockColumn({
        name: "avatar_image",
        display_name: "Avatar Image",
        base_type: TYPE.String,
        semantic_type: TYPE.AvatarURL,
        effective_type: TYPE.String,
      }),
    ],
    rows: [
      [
        "1",
        "https://www.metabase.com/images/logo.svg",
        "https://www.metabase.com/images/home/cloud.svg",
      ],
      [
        "2",
        "https://www.metabase.com/images/logo.svg",
        "https://www.metabase.com/images/home/cloud.svg",
      ],
      [
        "3",
        "https://www.metabase.com/images/logo.svg",
        "https://www.metabase.com/images/home/cloud.svg",
      ],
    ],
  }),
};

const objectDetailDescriptionCard = {
  data: createMockDatasetData({
    cols: [
      createMockColumn({
        name: "name",
        display_name: "Name",
        description: "The name of the user who owns an account",
      }),
      createMockColumn({
        name: "email",
        display_name: "Email",
        description: null,
      }),
    ],
    rows: [["Hudson Borer", "borer-hudson@yahoo.com"]],
  }),
};

describe("ObjectDetailsTable", () => {
  it("renders an object details table", () => {
    render(
      <DetailsTable
        columns={testDataset.cols}
        zoomedRow={testDataset.rows[1]}
        onVisualizationClick={() => null}
        visualizationIsClickable={() => false}
        settings={{
          column: () => null,
        }}
        isDashboard={false}
      />,
    );

    expect(
      screen.getAllByTestId("object-details-table-cell")[5],
    ).toHaveTextContent("Small Marble Shoes");
    expect(screen.getByText("Doohickey")).toBeInTheDocument();
  });

  it("should not open a drill popup", () => {
    const onVisualizationClickSpy = jest.fn();
    render(
      <DetailsTable
        columns={testDataset.cols}
        zoomedRow={testDataset.rows[1]}
        onVisualizationClick={() => null}
        visualizationIsClickable={onVisualizationClickSpy}
        settings={{
          column: () => null,
        }}
        isDashboard={false}
      />,
    );

    expect(screen.getByText("View more")).toBeInTheDocument();
    fireEvent.click(screen.getByText("View more"));

    expect(onVisualizationClickSpy).not.toHaveBeenCalled();
  });

  describe("image rendering", () => {
    it("should render an image if the column is an image url", () => {
      render(
        <DetailsTable
          columns={objectDetailImageCard.data.cols}
          zoomedRow={objectDetailImageCard.data.rows[1]}
          onVisualizationClick={() => null}
          visualizationIsClickable={() => false}
          settings={{
            column: () => null,
          }}
          isDashboard={false}
        />,
      );

      expect(
        screen.getByAltText(String(objectDetailImageCard.data.rows[1][1])),
      ).toBeInTheDocument();
    });

    it("should render an image if the column is an avatar image url", () => {
      render(
        <DetailsTable
          columns={objectDetailImageCard.data.cols}
          zoomedRow={objectDetailImageCard.data.rows[1]}
          onVisualizationClick={() => null}
          visualizationIsClickable={() => false}
          settings={{
            column: () => null,
          }}
          isDashboard={false}
        />,
      );

      expect(
        screen.getByAltText(String(objectDetailImageCard.data.rows[1][2])),
      ).toBeInTheDocument();
    });
  });

  describe("column descriptions", () => {
    const setupDescriptionCard = () =>
      render(
        <DetailsTable
          columns={objectDetailDescriptionCard.data.cols}
          zoomedRow={objectDetailDescriptionCard.data.rows[0]}
          onVisualizationClick={() => null}
          visualizationIsClickable={() => false}
          settings={{
            column: () => null,
          }}
          isDashboard={false}
        />,
      );

    it("should show the column description on hovering its info icon (#68682)", async () => {
      setupDescriptionCard();

      await userEvent.hover(screen.getByRole("img", { name: "info icon" }));

      expect(await screen.findByTestId("icon-tooltip")).toHaveTextContent(
        "The name of the user who owns an account",
      );
    });

    it("should not render an info icon for columns without a description (#68682)", () => {
      setupDescriptionCard();

      expect(screen.getAllByRole("img", { name: "info icon" })).toHaveLength(1);
    });
  });

  describe("link cells (metabase#87195)", () => {
    beforeAll(() => {
      registerJsxFormatting();
    });

    const linkColumn = createMockColumn({
      name: "ID",
      display_name: "ID",
      base_type: TYPE.Integer,
      semantic_type: TYPE.PK,
      effective_type: TYPE.Integer,
    });

    it("should open same-site link instead of running cell click actions", async () => {
      const onVisualizationClick = jest.fn();
      const { router } = renderWithProviders(
        <DetailsTable
          columns={[linkColumn]}
          zoomedRow={[42]}
          onVisualizationClick={onVisualizationClick}
          visualizationIsClickable={() => true}
          settings={{
            column: () => ({ view_as: "link", link_url: "/question/{{ID}}" }),
          }}
          isDashboard={false}
        />,
        { withRouter: true },
      );

      await userEvent.click(screen.getByRole("link", { name: "42" }));

      expect(router?.location.pathname).toBe("/question/42");
      expect(onVisualizationClick).not.toHaveBeenCalled();
    });
  });

  describe("json field rendering", () => {
    it("should properly display JSON semantic type data as JSON", () => {
      render(
        <DetailsTable
          columns={objectDetailCard.data.cols}
          zoomedRow={objectDetailCard.data.rows[0]}
          onVisualizationClick={() => null}
          visualizationIsClickable={() => false}
          settings={{}}
          isDashboard={false}
        />,
      );

      expect(screen.getByText(/"hey"/i)).toBeInTheDocument();
      expect(screen.getByText(/"yo"/i)).toBeInTheDocument();
    });

    it("should not crash rendering invalid JSON", () => {
      render(
        <DetailsTable
          columns={invalidObjectDetailCard.data.cols}
          zoomedRow={invalidObjectDetailCard.data.rows[0]}
          onVisualizationClick={() => null}
          visualizationIsClickable={() => false}
          settings={{}}
          isDashboard={false}
        />,
      );

      expect(screen.getByText(/i am not json/i)).toBeInTheDocument();
    });
  });
});
