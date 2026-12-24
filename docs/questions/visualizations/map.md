---
title: Maps
redirect_from:
  - /docs/latest/questions/sharing/visualizations/maps
description: "Maps in Metabase allow you to visualize geographic data either using coordinates or by region. Metabase gives you three types of maps : pin map for unaggregated data, grid map for histograms, and region map for distributions by regions like countries or states. You can also create custom maps."
---

# Maps

Metabase has three types of map visualization:

- [**Pin map**](#pin-map) for putting individual data points on a map using longitude and latitude coordinates;
- [**Grid map**](#grid-map) for distributing a large number of points over a specified area.
- [**Region map**](#region-maps) for data broken out by regions, like countries or states. Metabase comes with two built-in maps, but you can upload your own custom regions.

When you select the **Map** visualization setting, Metabase will automatically try and pick the best kind of map to use based on the table or result set, as long as the columns with the geographic data have the [right metadata](../../data-modeling/metadata/metadata-editing.md).

![Map types](https://cdn.metabase.com/docs/c67a8a537bbbc0a5bbcdb433dbe56e2b711bdc14fa57204e8f0bea922bed6683/map-types.png)

{% include youtube.html id='EewOLxHht1s' %}

## Pin map

Pin maps display markers or tiles for individual data points on the map. They work best for displaying small amounts of unaggregated geographic data.

### Pin map data shape

To build a pin map, you need a query that returns a result that has latitude and longitude columns. Metabase will put one pin on the map for each row in your table, based on the latitude and longitude fields. Other data in the rows will be shown in the tooltip, and won't otherwise affect the placement or shape of pins.

![Pin map data shape](https://cdn.metabase.com/docs/f0d81c6a95a7b0804b3181c28aafc54b80f2df460c929664a7fae74b7d68ddb3/pin-data-shape.png)
![Pin map with a tooltip](https://cdn.metabase.com/docs/1c9b0a8c120ea007a6f54b9355369fee48cfcd3cdad895dec60b1272151e332d/pin-map-with-tooltip.png)

Note that the tooltips will only be displayed when using the [marker pin type](#choose-pin-type).

### Create a pin map

To create a pin map:

1. Build a query with latitude and longitude columns for each data point (either in the query builder or using SQL);
2. Select **Visualization**, and pick **Map**;
3. If your query results have columns whose field type is set to latitude/longitude in [table metadata](../../data-modeling/metadata/metadata-editing.md#semantic-type), Metabase should build a pin map automatically.

   Otherwise, click on the **Gear** icon to go to visualization settings, choose **Map type: Pin map**, and pick columns that contain latitude and longitude coordinates.

### Choose pin type

Metabase can display individual data points on a map as markers or tiles (small squares).

![Pin types](https://cdn.metabase.com/docs/b302a41b53e191281c48c80cf3b11b2c2ee58d016558ebdefc70ec03ec181e84/pin-type.png)

Maps default to markers for results fewer than 1,000 rows, and to tiles for results with 1,000 rows or more.

To change the pin type:

1. While viewing the map, click the **gear** icon in the bottom left.
2. In the visualization settings, choose the pin type in the **Pin type** dropdown.
   - **Markers**. Each point is a pin, and you can hover over it to see its details. Maps default to markers for results with fewer than 1,000 rows.
   - **Tiles**. Each point is a small square, without tooltips. Maps default to tiles for results with 1,000 rows or more. Tile maps can show more points than marker maps (see below).

By default, marker maps show up to 2,000 points, the same limit as every chart that displays unaggregated data. To raise this limit on self-hosted Metabases, use the environment variable [`MB_UNAGGREGATED_QUERY_ROW_LIMIT`](../../configuring-metabase/environment-variables.md#mb_unaggregated_query_row_limit). This setting affects _all_ charts, not just pin maps, so raising it too much can slow down your Metabase and your browser.

Tile maps aren't limited to the rows in your results, so they can show more than 2,000 points. In very dense areas, though, a tile map might not show every point.

If you need to display a large number of geographic data points, consider using a grid map to display the distribution instead.

## Grid map

Grid map is an aggregated version of the pin map — like a heatmap for the distribution of pins. Grid map breaks the map into a grid based on latitude/longitude, and then colors each grid cell based on how many data points fall in it.

![Grid map](https://cdn.metabase.com/docs/5b0748045c5888e29d34b69ceffbb15bc093aed127df76f64557cc8c64c87ec5/grid-map.png)

### Grid map data shape

To create a grid map, you need to have a query returning a metric summarized by binned latitude/longitude coordinates.

![Example of data for grid map](https://cdn.metabase.com/docs/22bace8ffdc8701ad4835670771ea6371e36a0b2850c5713f67a70772860f7d6/latlong-binned-result.png)

If you're writing a query in the query builder, you can choose how to bin latitude/longitude in the **Group by** block. If you're writing a query in SQL, you'll need to add binning logic yourself.

![Binned latitude and longitude in the query builder](https://cdn.metabase.com/docs/4e6deac986c24ebaa05cf7dff0beac43e1653c99408b80f7e4477de0ed99d70d/bin-by-latlong.png)

### Create a grid map

To create a grid map:

1. Build a query with summary by binned latitude and longitude columns (either in the query builder or using SQL);
2. Select **Visualization**, and pick **Map**;
3. If your query results have columns whose field type is set to latitude/longitude in [table metadata](../../data-modeling/metadata/metadata-editing.md#semantic-type), Metabase should build a grid map automatically.

   Otherwise, click on the **Gear** icon to go to visualization settings, choose **Map type: grid map**, and pick columns that contain latitude and longitude coordinates.

4. If your query contains several metrics, you can pick the one you want to display in visualization settings.

## Region maps

Region maps display a distribution of aggregated data broken out by regions, like count of users by country.

Metabase comes with two built-in regions: [world map](#world-map) with countries, and the [United States map](#united-states-map) with states. Admins can [add custom regions](#custom-regions) in Admin settings.

![Three types of region maps](https://cdn.metabase.com/docs/d624b38125c99e2583655a1d9f524481dd716e5b88e7047c6e70571eec29817c/region-maps.png)

The legend on a region map shows the range of values for each color. See [Region map legends](./visualization-settings/legend.md#region-map-legends).

You can disable the default regions by setting the environment variable [`MB_DEFAULT_MAPS_ENABLED`](../../configuring-metabase/environment-variables.md#mb_default_maps_enabled).

### Region map data shape

To build a region map, you need a query (either a question built with the query builder, or a native query) with at least two columns: the column with the region name and the column with the metric that you want to display by region.

![Region map query example](https://cdn.metabase.com/docs/515df0b43d92d030bb7eb338f358e64b64ce1c979ac0e5922ada81f9e1e10047/region-map-query.png)

The region name in the query results must be an exact case-sensitive match to the region name: two-letter country code for world maps, two-letter state code or state name for the United States map, or the [region identifier](../../configuring-metabase/custom-maps.md) in the custom region.

To build a region map, you must have a column with a region name in your query results, even if your query results also have latitude/longitude coordinates. Metabase can't infer regions from latitude/longitude coordinates, and doesn't check whether the coordinates of a datapoint are consistent with the region for that data point.

### Create a region map

To create a region map:

1. Build a query with summary by region name (either in the query builder or using SQL).
2. Select **Visualization**, and pick **Map**;
3. Choose **Map type: region**;
4. Pick the region map: world map (built-in), United States (built-in), or
5. Pick the column with the region name in **Region field**
6. If your query contains several metrics, you can pick the one you want to display in **Metric field**.

You can change the base color used for the region map, but you can't currently use custom color gradients (for example, red to green), or change how Metabase bins the metric.

### World Map

To visualize your results in the format of a map of the world broken out by country, your result must contain a column with [two-letter ISO country codes](./country-codes.md), like "US" or "BR", or country names like "United States of America" or "Brazil". For example:

| Country code | Metric |
| ------------ | ------ |
| US           | 36     |
| BR           | 25     |
| IN           | 62     |
| RO           | 78     |

The country codes in the query results must match the two-letter codes exactly: if the country codes are lowercase or contain extra spaces, Metabase won't recognize them.

If your query result has columns with [semantic type](../../data-modeling/metadata/metadata-editing.md#semantic-type) "Country", Metabase should build a world map automatically. Otherwise, you can choose which columns to use as the country name in the **Region field** visualization setting.

You can connect the country column in the world region map to a "Location" type dashboard filter.

### United States map

Creating a map of the United States from your data requires your results to contain a column that contains names of states or two-letter state codes, for example "NM" or "New Mexico", for example:

| State      | Metric |
| ---------- | ------ |
| California | 45     |
| New York   | 56     |
| Texas      | 34     |
| Illinois   | 67     |

If your query result has columns with [semantic type](../../data-modeling/metadata/metadata-editing.md#semantic-type) "State", Metabase should build a US map automatically. Otherwise, you can choose which columns to use as the country name in the visualization settings.

You can connect the state column in the US region map to a "Location" type dashboard filter.

### Custom regions

Admins can add more regions - like Brazil states or NYC neighborhoods - by [adding custom GeoJSON maps](../../configuring-metabase/custom-maps.md) in **Admin** > **Settings** > **Maps**. Once custom maps have been added, you'll be able to select them when building a region map in map settings.

![Select a custom region](https://cdn.metabase.com/docs/7f94901cf1d836176f05d54649e43d5c950170511885f6958ab293004199b5c6/select-region-map.png)

Your query results must contain a column with values that match the _region identifier_ property in the custom map setting (not the region display name).

If you want to connect the region column in a custom region map to a dashboard filter, you'll need to use a "Text or Category" - not "Location" - dashboard filter type.

## Working with maps

### Drill-through

- **Pin map**: If the pin is linked to other tables, or there's too much information to fit in the tooltip, clicking on the pin will take you to a details page that displays a list of fields, as well as a list of connected tables.
- **Grid map**: If you click on a grid cell, you'll get an option to zoom in further into a cell.
- **World region map and US states region maps**: If your unaggregated data also contains latitude/longitude coordinates for each data point (in addition to the region name), then you'll get an option to zoom into a specific region, which will create a grid map of data points in that region binned by latitude/longitude. This only applies to the built-in region maps, not custom region maps.

### Set as default view

On pin and grid maps, the map resets to the default view every time the page is refreshed. To control what is displayed when someone opens a map (e.g. center around a specific point, with a specific level of zoom), adjust your map orientation. This will be the new default view that the map returns to after a page refresh.

### Draw box to filter

On pin and grid maps, filter boxes allow you to zoom in or filter data by a specific area.

You can click **Draw box to filter** and mouse over the map. To outline a section of the map, hold your mouse down and drag across the map to create a transparent blue box. Once you've outlined your target area, release your mouse, and your map will update to filter for data in the selected area. If you've set a default view, the view will remain stationary. If no default view is set, the view will zoom in on the selected area.

Drawing a box will add filters to your query.

## Customizing map tiles

Admins can customize the background tiles used for pin and grid maps, see [Changing the map tile server](../../configuring-metabase/custom-maps.md#map-tile-server). The tile server URL is visible to anyone who views a map, so it shouldn't contain a private key.

![Default and satellite tiles](https://cdn.metabase.com/docs/59e253df8f365aff7d6a5b3d7dd2e4786b10e9349332fd798ed1588cc82b9d53/map-tiles.png)

Currently, Metabase uses a single tile server per instance. You can't specify different tiles for different maps.

## Limitations

- Currently, you can't customize the following visualization settings on maps:

  - The color of pins on a pin map;
  - The color of bins on the grid map;
  - The number or size of bins for region maps.

- You can't combine different types of maps. For example, you can't put pins on a region map.
- You need to use category (not location) dashboard filter types when connecting custom region maps to dashboard filters.
- You can't specify different background tiles for different maps.

## When NOT to use a map to visualize geographic data

If the relative locations of regions on the map aren't the main focus of your visualization, consider using a bar or row chart instead. For example, sales by state are often better represented as a row or bar chart rather than a region map.

![Bar chart as alternative to map](https://cdn.metabase.com/docs/f58b837f92a3ac3fcf74e9ef20d9371dc70138ef54df8ea235433133437378ba/map-alternative.png)

## Further reading

- [Country codes](./country-codes.md)
- [Custom maps](../../configuring-metabase/custom-maps.md)
- [Data types and semantic types](../../data-modeling/metadata/semantic-types.md)
- [Line, bar, area, and row charts](./line-bar-and-area-charts.md)
- [Troubleshooting question and dashboard visualizations](../../troubleshooting-guide/visualization.md)
