# Updates history

## 0.6.6

- fix slider thumbs for newer FlatLaf;

## 0.6.5

- added "live mode", that shows partially uploaded tiles;
- added `LiveFallBackOrder` class that allows to show finer resolution tiles, if loaded;
- added checks on global lut table, if it is too big to fit the texture.

## 0.6.4

- fixes GPU memory allocation for data type.

## 0.6.3

- fixed out-of-bounds sampling for multi-resolution volumes.

## 0.6.2

 - fixes maximum number of resolution levels in the uploaded LUT.

## 0.6.1

 - for MSAA buffer, use `glTexImage2DMultisample` instead of `glTexStorage2DMultisample`, seems to be more widely supported;

## 0.6.0

 - large reordering of uniforms per volume to global;
 - brings maximum number of possible volumes to ~ 100, but there is still a problem with shader compilation; 

## 0.5.9

- change main scene buffer back to "regular" FBO. If needed, multisample can be used in render functions;
- added "flexible" FBO, wrapping around regular and multisample buffers;
- added extra quad rendering functions to `OffScreenFrameBufferWithDepth`; 
- modified `SegmentTemplate` for shader builder to work directly with strings;
- switched to pom 45.0.0;

## 0.5.8

- added multisampling anti-aliasing FBO for the scene part of the render.

## 0.5.7

- fixed nearest neighbor sampling of multi-resolution volumes in shader.

## 0.5.6

- removes the assumption that ViewerImgLoader#getCacheControl() of SpimData always returns a
VolatileGlobalCellCache.

## 0.5.5

- changes depth buffer interpolation from linear to nearest (fixes depth leakage);
- fixes stitching of dithered rendering mode for depth and color. 

## 0.5.4

- updates of LUT/alpha range sliders and both gamma sliders happens simultaneously;
- stores the value of "sync" checkbox per converter setup + updates it on change;
- possibility to change text overlay color (if canvas background color is not black);
- sync to BVV 0.4.2 version. 

## 0.5.3

- graceful handling of setting selected sources from outside;

## 0.5.2

- added 32-bit images support;

## 0.5.1

- added isosurface rendering of volumes;
- updated to scijava POM 42.0.0;

## 0.5.0

- added loading of 8-bit images;
- added separate rendering of opaque and transparent objects of the scene;
- added depth writing for "volumetric" rendering, allowing occlusion of transparent objects;
- fixed "fake" interpolation;
- added tooltips to converter setup panels;

## 0.4.0

- added orthographic projection rendering (>viewer->setProjectionType);
- remade range and value (regular) sliders, no dependence on jide library;
- sliders color can be changed, double click expands range slider;
- clip interval is now in BVV world coordinates;
- clip transform is now "inverted" in shaders, i.e. can be treated as normal;
- volume rendering now happens from -0.5 pixel width till (N-1)+0.5, where N is pixel number;
- added "fake" linear interpolation for -0.5 till 0.0 rendering range in trilinear interpolation mode;
- added exposed source selection listeners in the source table;
- added function to select sources in source table from outside programmatically;

## 0.3.4

- updated to scijava POM 40.0.0;

## 0.3.3

- fixed thrown exception during BVV restart;

----------
Developed in <a href='http://cellbiology.science.uu.nl/'>Cell Biology group</a> of Utrecht University.  
<a href="mailto:katpyxa@gmail.com">E-mail</a> for any questions or tag <a href="https://forum.image.sc/u/ekatrukha/summary">@ekatrukha</a> at <a href="https://forum.image.sc/">image.sc</a> forum.

