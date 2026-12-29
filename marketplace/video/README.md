# Marketplace film

`film.blood` is the 69-second film on the plugin page: <https://youtu.be/NXPUZak2Cbc>. It is written in Blood for
[Bloodshot](https://github.com/anomalyco/bloodshot) and was rendered with revision `c6153d6`. Picture, timing and soundtrack are all
in that file. The IDE is redrawn and animated after the plugin's behaviour, on the code of `../demo`. `bloodlines.mp4` is the
rendered film; it is large and not in git.

The look is the plugin's own: the red and cream of its icon, rounded lines and JetBrains Mono. It keeps away from the typefaces
and torn labels of blood-lang.org, and the film says that the plugin is independent. It names no Blood version.

`icon.png` is the plugin icon. The fonts are JetBrains Mono (Regular, Italic, Bold, ExtraBold `.ttf`) and Inter (Regular,
SemiBold `.otf`), both under the SIL Open Font License; IntelliJ IDEA has them in `jbr/Contents/Home/lib/fonts`.

To render, in a Bloodshot checkout after `./scripts/bloodshot setup`, with `VIDEO` set to this directory and `FONTS` to the fonts:

```bash
mkdir -p assets/bloodlines && cp "$VIDEO/icon.png" "$FONTS"/JetBrainsMono-{Regular,Italic,Bold,ExtraBold}.ttf "$FONTS"/Inter-{Regular,SemiBold}.otf assets/bloodlines/ && cp "$VIDEO/film.blood" src/examples/flagship/bloodlines.blood
```

```bash
./scripts/bloodshot build bloodlines && ./target/bloodlines -o target/bloodlines.mp4 --preset print --no-verify
```

Marketplace takes a YouTube link, not a file: upload the film there, then set the link as Preview Video on the plugin's edit page.
