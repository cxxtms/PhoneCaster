# PhoneCaster 图标 prompt

Android 图标由两层组成：背景铺满整个方块，图案放在中间。手机会把它裁成圆形或圆角方形，所以图案要留足边距。
先用第 1 条定下样子，再用第 2、3 条各生成一层。

## 1. 完整图标（先用这条挑样子）

```text
App icon for "PhoneCaster", an Android app that sends web pages and photos from a phone to a TV.

Subject: a simple upright smartphone at the lower left, overlapping the corner of a wide TV screen behind it at the upper right. One bold beam of light widens from the phone's screen onto the TV screen, so the two shapes read as a single symbol. No other objects.

Style: modern flat vector icon with soft geometric shapes, thick even forms, rounded corners and a very subtle gradient for depth. Clean, friendly and confident. It must stay readable at 48 pixels.

Colors: deep indigo to violet background (#3B2A8C to #6750A4), white phone and TV shapes, one warm amber accent (#FFB74D) for the beam of light.

Composition: perfectly square 1:1 image, front view, centered. The whole symbol fits inside the central 60% of the canvas with generous empty space around it. The background fills the entire square to every edge.

Do not include: text, letters, numbers, logos, Wi-Fi arcs, the Google Cast symbol, brand marks, photo-realistic hardware, hands, rounded icon frame, border, drop shadow around the canvas, mockup, or more than one icon.
```

## 2. 前景层（把第 1 条选中的图一起上传）

```text
Using the attached icon as the exact reference, recreate only the symbol: the phone, the TV and the beam of light. Keep the same shapes, proportions, colors and position. Remove the background completely and output a transparent PNG, square 1:1, 1024 × 1024. The whole symbol stays inside the central 60% of the canvas. No background color, no shadow outside the shapes, no text, no frame.
```

如果模型不能输出透明背景，把 “output a transparent PNG” 换成 “place it on a flat pure green (#00FF00) background”，之后可以抠掉。

## 3. 背景层

```text
A plain square app icon background, 1:1, 1024 × 1024. A smooth diagonal gradient from deep indigo (#3B2A8C) at the top left to violet (#6750A4) at the bottom right, filling the image to every edge. No objects, no symbol, no text, no texture, no border, no vignette.
```

## 换个方向

想要别的感觉，把第 1 条的 Subject 换成下面任意一段，其余不变：

```text
Subject: a single wide TV screen shape whose lower left corner turns into a small upright smartphone, drawn as one continuous thick white line. A small amber play triangle sits in the middle of the screen.
```

```text
Subject: a small white paper plane made of one folded web page, flying from a smartphone at the bottom left toward a simple TV screen at the top right, leaving one short amber trail.
```

## 挑图时看什么

- 缩到指甲盖大小，还能看出是手机和电视。
- 图案没有碰到边，裁成圆形也不缺角。
- 没有文字，也不像 Google Cast 的图标。
