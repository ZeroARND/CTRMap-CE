package ctrmap.formats.generic.xobj;

import ctrmap.formats.common.FormatIOExConfig;

public class OBJExportSettings implements FormatIOExConfig {

	public final boolean VCOL_ENABLE;
	public final boolean VCOL_TRIFINDO;
	public final boolean TEX_DIR_SEPARATE;
	/**
	 * Make exported UVs match the viewport: bake the material texture SRT into the UVs,
	 * and bake MIRRORED_REPEAT wrapping by splitting faces on mirror boundaries and
	 * folding their UVs. Textures are exported unchanged.
	 */
	public final boolean BAKE_MIRROR;

	public OBJExportSettings(boolean isVCol, boolean isVColTrifindoFormat, boolean isTexDirSeparate) {
		this(isVCol, isVColTrifindoFormat, isTexDirSeparate, true);
	}

	public OBJExportSettings(boolean isVCol, boolean isVColTrifindoFormat, boolean isTexDirSeparate, boolean bakeMirror) {
		VCOL_ENABLE = isVCol;
		VCOL_TRIFINDO = isVColTrifindoFormat;
		TEX_DIR_SEPARATE = isTexDirSeparate;
		BAKE_MIRROR = bakeMirror;
	}
}
