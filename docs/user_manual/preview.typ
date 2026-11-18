// An SDK-free stand-in for the ATAK SDK's formatting.typ, written for this repo: the same two functions with a plain
// layout, so that the manual compiles and its images resolve without the SDK (CI's manual-preview job, README.md).
// The PDF that ships is built with the SDK's own template; never copy that template here.
#let userguide(plugin-name: none, plugin-version: none, platform: none, platform-version: none, body) = {
  set page(paper: "presentation-16-9", margin: 1.5cm)
  set text(size: 14pt)
  page(align(center + horizon)[
    #text(size: 32pt, weight: "bold", plugin-name)

    #plugin-version, #platform #platform-version

    #text(fill: gray)[Preview, not the SDK's template]
  ])
  body
}

#let tak-slide(body) = page(body)
