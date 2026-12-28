package com.skiiwa.crewassistant

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal glTF 2.0 binary loader for the provisional Living Icon avatars and dots.
 *  Supports what those files use: baked transforms, float32 POSITION/NORMAL, uint16 indices, base-color materials. */
class GlbModel(val parts: List<Part>) {

    class Part(
        val name: String,
        val positions: ByteBuffer,
        val normals: ByteBuffer,
        val indices: ByteBuffer,
        val indexCount: Int,
        val color: FloatArray,
        val cx: Float, val cy: Float, val cz: Float,
    )

    companion object {
        fun parse(bytes: ByteArray): GlbModel {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bb.int == 0x46546C67) { "not a glb" }
            bb.int; bb.int
            val jsonLen = bb.int; bb.int
            val jsonBytes = ByteArray(jsonLen)
            bb.get(jsonBytes)
            val json = JSONObject(String(jsonBytes, Charsets.UTF_8))
            val binLen = bb.int; bb.int
            val binStart = bb.position()
            val bin = ByteBuffer.wrap(bytes, binStart, binLen).slice().order(ByteOrder.LITTLE_ENDIAN)

            val nodes = json.getJSONArray("nodes")
            val meshes = json.getJSONArray("meshes")
            val accessors = json.getJSONArray("accessors")
            val views = json.getJSONArray("bufferViews")
            val materials = json.optJSONArray("materials")

            fun viewOffset(acc: JSONObject): Pair<Int, Int> {
                val bv = views.getJSONObject(acc.getInt("bufferView"))
                val off = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
                return off to bv.optInt("byteStride", 0)
            }

            fun floats(accIndex: Int): ByteBuffer {
                val acc = accessors.getJSONObject(accIndex)
                require(acc.getInt("componentType") == 5126) { "expected float32" }
                val comps = if (acc.getString("type") == "VEC3") 3 else 1
                val (off, stride) = viewOffset(acc)
                val count = acc.getInt("count")
                val out = ByteBuffer.allocateDirect(count * comps * 4).order(ByteOrder.nativeOrder())
                val fb = out.asFloatBuffer()
                val step = if (stride > 0) stride else comps * 4
                for (i in 0 until count) for (c in 0 until comps) fb.put(bin.getFloat(off + i * step + c * 4))
                out.position(0)
                return out
            }

            fun shorts(accIndex: Int): Pair<ByteBuffer, Int> {
                val acc = accessors.getJSONObject(accIndex)
                val ct = acc.getInt("componentType")
                val (off, _) = viewOffset(acc)
                val count = acc.getInt("count")
                val out = ByteBuffer.allocateDirect(count * 2).order(ByteOrder.nativeOrder())
                val sb = out.asShortBuffer()
                for (i in 0 until count) {
                    val v = when (ct) {
                        5123 -> bin.getShort(off + i * 2).toInt() and 0xFFFF
                        5121 -> bin.get(off + i).toInt() and 0xFF
                        5125 -> bin.getInt(off + i * 4)
                        else -> throw IllegalArgumentException("index type " + ct)
                    }
                    sb.put(v.toShort())
                }
                out.position(0)
                return out to count
            }

            val parts = ArrayList<Part>()
            for (n in 0 until nodes.length()) {
                val node = nodes.getJSONObject(n)
                if (!node.has("mesh")) continue
                val prims = meshes.getJSONObject(node.getInt("mesh")).getJSONArray("primitives")
                for (p in 0 until prims.length()) {
                    val prim = prims.getJSONObject(p)
                    val attrs = prim.getJSONObject("attributes")
                    val posAcc = accessors.getJSONObject(attrs.getInt("POSITION"))
                    val pos = floats(attrs.getInt("POSITION"))
                    val nrm = floats(attrs.getInt("NORMAL"))
                    val (idx, idxCount) = shorts(prim.getInt("indices"))
                    val color = floatArrayOf(0.8f, 0.8f, 0.8f, 1f)
                    if (materials != null && prim.has("material")) {
                        val pbr = materials.getJSONObject(prim.getInt("material")).optJSONObject("pbrMetallicRoughness")
                        val bc = pbr?.optJSONArray("baseColorFactor")
                        if (bc != null) for (k in 0 until 4) color[k] = bc.getDouble(k).toFloat()
                    }
                    var cx = 0f; var cy = 0f; var cz = 0f
                    val mn = posAcc.optJSONArray("min"); val mx = posAcc.optJSONArray("max")
                    if (mn != null && mx != null) {
                        cx = ((mn.getDouble(0) + mx.getDouble(0)) / 2).toFloat()
                        cy = ((mn.getDouble(1) + mx.getDouble(1)) / 2).toFloat()
                        cz = ((mn.getDouble(2) + mx.getDouble(2)) / 2).toFloat()
                    }
                    parts.add(Part(node.optString("name", "part" + n), pos, nrm, idx, idxCount, color, cx, cy, cz))
                }
            }
            return GlbModel(parts)
        }
    }
}
