package ctrmap.formats.generic.xobj;

import ctrmap.renderer.scene.model.Mesh;
import ctrmap.renderer.scene.model.PrimitiveType;
import ctrmap.renderer.scene.model.Vertex;
import ctrmap.renderer.scene.texturing.Material;
import ctrmap.renderer.scene.texturing.MaterialParams;
import ctrmap.renderer.scene.texturing.TextureMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import xstandard.math.vec.RGBA;
import xstandard.math.vec.Vec3f;

/**
 * Bakes the material texture SRT and MIRRORED_REPEAT texture wrapping into OBJ geometry/UVs.
 *
 * Wavefront MTL cannot express mirrored wrapping. Instead of altering the
 * texture, faces are split along every integer UV line on the mirrored
 * axes, and each resulting piece has its UVs folded into [0,1] with the
 * correct orientation:
 *   even cell k: u' = u - k        (original)
 *   odd  cell k: u' = (k + 1) - u  (flipped)
 * Sampling the ORIGINAL texture at u' is then identical to sampling it at u
 * with GL_MIRRORED_REPEAT, which is what the CTRMap viewport (and the DS
 * hardware) do. Textures are exported unchanged.
 *
 * Faces that do not cross a mirror boundary are only re-UV'd, not split.
 * Positions shared between faces keep a shared index, so mesh connectivity
 * is preserved; UVs are written per face corner.
 */
public class OBJMirrorUnwrap {

	private static final float EPS = 1e-4f;

	private OBJMirrorUnwrap() {
	}

	public static TextureMapper getMapper(Material mat) {
		if (mat == null || mat.textures.isEmpty()) {
			return null;
		}
		return mat.textures.get(0);
	}

	public static boolean isMirrorU(Material mat) {
		TextureMapper m = getMapper(mat);
		return m != null && m.mapU == MaterialParams.TextureWrap.MIRRORED_REPEAT;
	}

	public static boolean isMirrorV(Material mat) {
		TextureMapper m = getMapper(mat);
		return m != null && m.mapV == MaterialParams.TextureWrap.MIRRORED_REPEAT;
	}

	public static Material resolveMaterial(Mesh mesh, MTLFile mtllib) {
		if (mesh == null || mesh.materialName == null) {
			return null;
		}
		if (mesh.parentModel != null) {
			Material m = mesh.parentModel.getMaterialByName(mesh.materialName);
			if (m != null) {
				return m;
			}
		}
		if (mtllib != null) {
			for (Material m : mtllib.materials) {
				if (mesh.materialName.equals(m.name)) {
					return m;
				}
			}
		}
		return null;
	}

	/**
	 * Texture coordinate transform from the material's bind SRT, built exactly as
	 * MeshRenderFlow.passFragShaderUniforms builds mta_transform for the viewport
	 * (M = Scale * Translate(rotation-origin compensated) * Rotate, applied to (u, v, 0, 1)).
	 * Returns null when the transform is identity.
	 */
	public static float[] getUVTransform(Material mat) {
		TextureMapper m = getMapper(mat);
		if (m == null || m.mapMode != MaterialParams.TextureMapMode.UV_MAP) {
			return null;
		}
		float sx = m.bindScale.x;
		float sy = m.bindScale.y;
		float r = m.bindRotation;
		float tx = -m.bindTranslation.x;
		float ty = m.bindTranslation.y;
		if (sx == 1f && sy == 1f && r == 0f && tx == 0f && ty == 0f) {
			return null;
		}
		float sin = (float) Math.sin(r);
		float cos = (float) Math.cos(r);
		//getRotationByOrigin(t, r, 0.5f)
		float origin = 0.5f;
		float t0x = (origin - (origin * cos - origin * sin)) + tx;
		float t0y = (origin - (origin * cos + origin * sin)) + ty;
		//u' = sx * (cos*u - sin*v + t0x), v' = sy * (sin*u + cos*v + t0y)
		return new float[]{sx * cos, -sx * sin, sx * t0x, sy * sin, sy * cos, sy * t0y};
	}

	public static float[] applyUVTransform(float[] xf, float u, float v) {
		if (xf == null) {
			return new float[]{u, v};
		}
		return new float[]{
			xf[0] * u + xf[1] * v + xf[2],
			xf[3] * u + xf[4] * v + xf[5]
		};
	}

	/**
	 * Result of baking a mesh.
	 * vertices: original vertices followed by vertices created by splitting.
	 * faces: vertex indices (into vertices) per face, 3 or 4 corners.
	 * faceUVs: folded UV per face corner, parallel to faces.
	 */
	public static class BakedMesh {

		public final List<Vertex> vertices = new ArrayList<>();
		public final List<int[]> faces = new ArrayList<>();
		public final List<float[][]> faceUVs = new ArrayList<>();
		public int splitFaceCount = 0;

		public int getCornerCount() {
			int c = 0;
			for (int[] f : faces) {
				c += f.length;
			}
			return c;
		}
	}

	private static class PVert {

		final int idx;
		final float u;
		final float v;

		PVert(int idx, float u, float v) {
			this.idx = idx;
			this.u = u;
			this.v = v;
		}

		float get(int axis) {
			return axis == 0 ? u : v;
		}
	}

	/**
	 * @param mesh Mesh of primitive type TRIS or QUADS (sanitized by PrimitiveConverter) with UV layer 0.
	 */
	public static BakedMesh bake(Mesh mesh, boolean mirU, boolean mirV, float[] uvTransform) {
		int stride = mesh.primitiveType == PrimitiveType.QUADS ? 4 : 3;

		BakedMesh out = new BakedMesh();
		out.vertices.addAll(mesh.vertices);

		Map<String, Integer> splitVertexCache = new HashMap<>();

		int faceCount = mesh.getVertexCount() / stride;
		for (int faceIndex = 0; faceIndex < faceCount; faceIndex++) {
			List<PVert> poly = new ArrayList<>(stride);
			for (int i = 0; i < stride; i++) {
				int off = faceIndex * stride + i;
				int vi = mesh.useIBO ? mesh.indices.get(off) : off;
				Vertex vtx = out.vertices.get(vi);
				float[] tuv = applyUVTransform(uvTransform, vtx.uv[0].x, vtx.uv[0].y);
				poly.add(new PVert(vi, tuv[0], tuv[1]));
			}

			List<List<PVert>> pieces = new ArrayList<>();
			pieces.add(poly);
			if (mirU) {
				pieces = splitAll(pieces, 0, mesh, out, splitVertexCache);
			}
			if (mirV) {
				pieces = splitAll(pieces, 1, mesh, out, splitVertexCache);
			}
			if (pieces.size() > 1) {
				out.splitFaceCount++;
			}

			for (List<PVert> piece : pieces) {
				emitPiece(piece, mirU, mirV, out);
			}
		}

		return out;
	}

	private static List<List<PVert>> splitAll(List<List<PVert>> pieces, int axis, Mesh mesh, BakedMesh out, Map<String, Integer> cache) {
		List<List<PVert>> result = new ArrayList<>();
		for (List<PVert> piece : pieces) {
			List<List<PVert>> work = new ArrayList<>();
			work.add(piece);

			float min = Float.MAX_VALUE;
			float max = -Float.MAX_VALUE;
			for (PVert p : piece) {
				min = Math.min(min, p.get(axis));
				max = Math.max(max, p.get(axis));
			}

			for (int line = (int) Math.floor(min) + 1; line <= (int) Math.ceil(max) - 1; line++) {
				if (!(min < line - EPS && max > line + EPS)) {
					continue;
				}
				List<List<PVert>> next = new ArrayList<>();
				for (List<PVert> w : work) {
					splitPolygon(w, axis, line, mesh, out, cache, next);
				}
				work = next;
			}
			result.addAll(work);
		}
		return result;
	}

	private static void splitPolygon(List<PVert> poly, int axis, int line, Mesh mesh, BakedMesh out, Map<String, Integer> cache, List<List<PVert>> dest) {
		boolean anyBelow = false;
		boolean anyAbove = false;
		for (PVert p : poly) {
			float d = p.get(axis) - line;
			if (d < -EPS) {
				anyBelow = true;
			} else if (d > EPS) {
				anyAbove = true;
			}
		}
		if (!(anyBelow && anyAbove)) {
			dest.add(poly);
			return;
		}

		List<PVert> below = new ArrayList<>();
		List<PVert> above = new ArrayList<>();

		int n = poly.size();
		for (int i = 0; i < n; i++) {
			PVert a = poly.get(i);
			PVert b = poly.get((i + 1) % n);
			float da = a.get(axis) - line;
			float db = b.get(axis) - line;
			int sa = sign(da);
			int sb = sign(db);

			if (sa <= 0) {
				below.add(a);
			}
			if (sa >= 0) {
				above.add(a);
			}
			if ((sa < 0 && sb > 0) || (sa > 0 && sb < 0)) {
				float t = da / (da - db);
				PVert s = createSplitVertex(a, b, t, axis, line, mesh, out, cache);
				below.add(s);
				above.add(s);
			}
		}

		if (below.size() >= 3) {
			dest.add(below);
		}
		if (above.size() >= 3) {
			dest.add(above);
		}
	}

	private static int sign(float d) {
		return d < -EPS ? -1 : (d > EPS ? 1 : 0);
	}

	private static PVert createSplitVertex(PVert a, PVert b, float t, int axis, int line, Mesh mesh, BakedMesh out, Map<String, Integer> cache) {
		float u = a.u + (b.u - a.u) * t;
		float v = a.v + (b.v - a.v) * t;
		if (axis == 0) {
			u = line;
		} else {
			v = line;
		}

		//Share split vertices between adjacent faces that split the same edge at the same point
		int lo = Math.min(a.idx, b.idx);
		int hi = Math.max(a.idx, b.idx);
		float tKey = (a.idx == lo) ? t : 1f - t;
		String key = lo + ":" + hi + ":" + Math.round(tKey * 100000f);

		Integer cached = cache.get(key);
		if (cached != null) {
			return new PVert(cached, u, v);
		}

		Vertex va = out.vertices.get(a.idx);
		Vertex vb = out.vertices.get(b.idx);
		Vertex nv = new Vertex(va, mesh);

		nv.position = lerp(va.position, vb.position, t);
		if (mesh.hasNormal && va.normal != null && vb.normal != null) {
			Vec3f nrm = lerp(va.normal, vb.normal, t);
			if (nrm.lengthSquared() > 0f) {
				nrm.normalize();
			}
			nv.normal = nrm;
		}
		if (mesh.hasColor) {
			nv.color = new RGBA(va.color, vb.color, t);
		}

		int idx = out.vertices.size();
		out.vertices.add(nv);
		cache.put(key, idx);
		return new PVert(idx, u, v);
	}

	private static Vec3f lerp(Vec3f a, Vec3f b, float t) {
		return new Vec3f(
			a.x + (b.x - a.x) * t,
			a.y + (b.y - a.y) * t,
			a.z + (b.z - a.z) * t
		);
	}

	private static float fold(float x, float cell) {
		int k = (int) cell;
		float r = ((k & 1) == 0) ? (x - k) : ((k + 1) - x);
		//clamp tiny float error at cell edges
		if (r < 0f && r > -EPS) {
			r = 0f;
		} else if (r > 1f && r < 1f + EPS) {
			r = 1f;
		}
		return r;
	}

	private static void emitPiece(List<PVert> piece, boolean mirU, boolean mirV, BakedMesh out) {
		float cu = 0f;
		float cv = 0f;
		for (PVert p : piece) {
			cu += p.u;
			cv += p.v;
		}
		cu = (float) Math.floor(cu / piece.size());
		cv = (float) Math.floor(cv / piece.size());

		int n = piece.size();
		float[][] uvs = new float[n][];
		int[] idx = new int[n];
		for (int i = 0; i < n; i++) {
			PVert p = piece.get(i);
			idx[i] = p.idx;
			uvs[i] = new float[]{
				mirU ? fold(p.u, cu) : p.u,
				mirV ? fold(p.v, cv) : p.v
			};
		}

		if (n <= 4) {
			out.faces.add(idx);
			out.faceUVs.add(uvs);
		} else {
			//convex piece (clipped tri/quad) - fan triangulate, DS/PDSMS only accepts tris/quads
			for (int i = 1; i < n - 1; i++) {
				out.faces.add(new int[]{idx[0], idx[i], idx[i + 1]});
				out.faceUVs.add(new float[][]{uvs[0], uvs[i], uvs[i + 1]});
			}
		}
	}
}
