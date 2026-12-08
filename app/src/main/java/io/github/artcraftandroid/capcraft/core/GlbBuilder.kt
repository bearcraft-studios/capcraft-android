package io.github.artcraftandroid.capcraft.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class FilamentPresetInfo(
    val id: String,
    val name: String,
    val category: String,
    val baseColorRgba: FloatArray,
    val metallic: Float,
    val roughness: Float,
    val emissiveRgb: FloatArray = floatArrayOf(0f, 0f, 0f),
)

/**
 * Pure-Kotlin binary glTF 2.0 (`.glb`) generator so built-in 3D presets render natively
 * through Google Filament's `AssetLoader` + `UbershaderProvider` without external `.filamat` binaries.
 */
internal object GlbBuilder {
    val PRESETS: List<FilamentPresetInfo> = listOf(
        FilamentPresetInfo("filament.chrome_cube", "Chrome Cube", "Studio", floatArrayOf(0.88f, 0.93f, 0.98f, 1f), 1.0f, 0.14f, floatArrayOf(0.02f, 0.08f, 0.12f)),
        FilamentPresetInfo("filament.gold_gem", "Gold Gem", "Luxury", floatArrayOf(0.98f, 0.78f, 0.22f, 1f), 1.0f, 0.16f, floatArrayOf(0.12f, 0.08f, 0.0f)),
        FilamentPresetInfo("filament.neon_torus", "Neon Torus", "Cyber", floatArrayOf(0.05f, 0.85f, 0.96f, 1f), 0.72f, 0.22f, floatArrayOf(0.0f, 0.35f, 0.45f)),
        FilamentPresetInfo("filament.holo_sphere", "Orb Sphere", "Tech", floatArrayOf(0.46f, 0.38f, 1.0f, 1f), 0.88f, 0.12f, floatArrayOf(0.12f, 0.08f, 0.32f)),
        FilamentPresetInfo("filament.holo_pyramid", "Holo Prism", "Tech", floatArrayOf(1.0f, 0.24f, 0.56f, 1f), 0.78f, 0.2f, floatArrayOf(0.28f, 0.04f, 0.14f)),
    )

    fun buildPresetGlb(presetId: String): ByteBuffer {
        val info = PRESETS.firstOrNull { it.id == presetId } ?: PRESETS.first()
        val mesh = when (info.id) {
            "filament.gold_gem" -> buildDiamondGeometry()
            "filament.neon_torus" -> buildTorusGeometry(0.75f, 0.25f, 36, 18)
            "filament.holo_sphere" -> buildSphereGeometry(0.85f, 28, 18)
            "filament.holo_pyramid" -> buildPyramidGeometry()
            else -> buildCubeGeometry(1.1f)
        }
        return encodeGlb(mesh, info)
    }

    private data class MeshData(
        val positions: FloatArray,
        val normals: FloatArray,
        val indices: ShortArray,
        val minPos: FloatArray,
        val maxPos: FloatArray,
    )

    private fun encodeGlb(mesh: MeshData, info: FilamentPresetInfo): ByteBuffer {
        val posBytes = mesh.positions.size * 4
        val normBytes = mesh.normals.size * 4
        val idxBytes = mesh.indices.size * 2
        val rawBinSize = posBytes + normBytes + idxBytes
        val paddedBinSize = (rawBinSize + 3) and -4

        val bin = ByteBuffer.allocate(paddedBinSize).order(ByteOrder.LITTLE_ENDIAN)
        for (f in mesh.positions) bin.putFloat(f)
        for (f in mesh.normals) bin.putFloat(f)
        for (s in mesh.indices) bin.putShort(s)
        while (bin.position() < paddedBinSize) bin.put(0.toByte())

        val vCount = mesh.positions.size / 3
        val jsonStr = buildString {
            append("""{"asset":{"version":"2.0","generator":"CapCraftGlbBuilder"},""")
            append(""""scene":0,"scenes":[{"nodes":[0]}],""")
            append(""""nodes":[{"mesh":0,"name":"${info.name}"}],""")
            append(""""meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1},"indices":2,"material":0}]}],""")
            append(""""materials":[{"name":"PBR","doubleSided":true,"pbrMetallicRoughness":{"baseColorFactor":[${info.baseColorRgba[0]},${info.baseColorRgba[1]},${info.baseColorRgba[2]},${info.baseColorRgba[3]}],"metallicFactor":${info.metallic},"roughnessFactor":${info.roughness}},"emissiveFactor":[${info.emissiveRgb[0]},${info.emissiveRgb[1]},${info.emissiveRgb[2]}]}],""")
            append(""""buffers":[{"byteLength":$paddedBinSize}],""")
            append(""""bufferViews":[""")
            append("""{"buffer":0,"byteOffset":0,"byteLength":$posBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":$posBytes,"byteLength":$normBytes,"target":34962},""")
            append("""{"buffer":0,"byteOffset":${posBytes + normBytes},"byteLength":$idxBytes,"target":34963}],""")
            append(""""accessors":[""")
            append("""{"bufferView":0,"componentType":5126,"count":$vCount,"type":"VEC3","min":[${mesh.minPos[0]},${mesh.minPos[1]},${mesh.minPos[2]}],"max":[${mesh.maxPos[0]},${mesh.maxPos[1]},${mesh.maxPos[2]}]},""")
            append("""{"bufferView":1,"componentType":5126,"count":$vCount,"type":"VEC3"},""")
            append("""{"bufferView":2,"componentType":5123,"count":${mesh.indices.size},"type":"SCALAR"}]}""")
        }

        val rawJson = jsonStr.toByteArray(Charsets.UTF_8)
        val paddedJsonSize = (rawJson.size + 3) and -4
        val totalLen = 12 + 8 + paddedJsonSize + 8 + paddedBinSize

        val out = ByteBuffer.allocateDirect(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        // GLB Header
        out.putInt(0x46546C67) // "glTF"
        out.putInt(2)          // version 2
        out.putInt(totalLen)
        // JSON chunk
        out.putInt(paddedJsonSize)
        out.putInt(0x4E4F534A) // "JSON"
        out.put(rawJson)
        repeat(paddedJsonSize - rawJson.size) { out.put(0x20.toByte()) }
        // BIN chunk
        out.putInt(paddedBinSize)
        out.putInt(0x004E4942) // "BIN\0"
        out.put(bin.array())
        out.flip()
        return out
    }

    private fun buildCubeGeometry(size: Float): MeshData {
        val h = size * 0.5f
        val posList = ArrayList<Float>(72)
        val normList = ArrayList<Float>(72)
        val idxList = ArrayList<Short>(36)
        val faces = arrayOf(
            Pair(floatArrayOf(0f, 0f, 1f), floatArrayOf(-h, -h, h, h, -h, h, h, h, h, -h, h, h)),
            Pair(floatArrayOf(0f, 0f, -1f), floatArrayOf(h, -h, -h, -h, -h, -h, -h, h, -h, h, h, -h)),
            Pair(floatArrayOf(0f, 1f, 0f), floatArrayOf(-h, h, h, h, h, h, h, h, -h, -h, h, -h)),
            Pair(floatArrayOf(0f, -1f, 0f), floatArrayOf(-h, -h, -h, h, -h, -h, h, -h, h, -h, -h, h)),
            Pair(floatArrayOf(1f, 0f, 0f), floatArrayOf(h, -h, h, h, -h, -h, h, h, -h, h, h, h)),
            Pair(floatArrayOf(-1f, 0f, 0f), floatArrayOf(-h, -h, -h, -h, -h, h, -h, h, h, -h, h, -h)),
        )
        faces.forEachIndexed { fi, (n, v) ->
            val base = fi * 4
            for (k in 0..3) {
                posList.add(v[k * 3]); posList.add(v[k * 3 + 1]); posList.add(v[k * 3 + 2])
                normList.add(n[0]); normList.add(n[1]); normList.add(n[2])
            }
            idxList.add(base.toShort()); idxList.add((base + 1).toShort()); idxList.add((base + 2).toShort())
            idxList.add(base.toShort()); idxList.add((base + 2).toShort()); idxList.add((base + 3).toShort())
        }
        return finalizeMesh(posList, normList, idxList)
    }

    private fun buildDiamondGeometry(): MeshData {
        val top = floatArrayOf(0f, 0.95f, 0f)
        val bot = floatArrayOf(0f, -0.95f, 0f)
        val ring = Array(6) { i ->
            val a = i * (PI / 3.0)
            floatArrayOf((cos(a) * 0.72).toFloat(), 0.08f, (sin(a) * 0.72).toFloat())
        }
        val pos = ArrayList<Float>()
        val norm = ArrayList<Float>()
        val idx = ArrayList<Short>()
        fun addTri(a: FloatArray, b: FloatArray, c: FloatArray) {
            val ux = b[0] - a[0]; val uy = b[1] - a[1]; val uz = b[2] - a[2]
            val vx = c[0] - a[0]; val vy = c[1] - a[1]; val vz = c[2] - a[2]
            var nx = uy * vz - uz * vy
            var ny = uz * vx - ux * vz
            var nz = ux * vy - uy * vx
            val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-5f)
            nx /= len; ny /= len; nz /= len
            val base = pos.size / 3
            for (p in arrayOf(a, b, c)) {
                pos.add(p[0]); pos.add(p[1]); pos.add(p[2])
                norm.add(nx); norm.add(ny); norm.add(nz)
            }
            idx.add(base.toShort()); idx.add((base + 1).toShort()); idx.add((base + 2).toShort())
        }
        for (i in 0 until 6) {
            val next = (i + 1) % 6
            addTri(top, ring[next], ring[i])
            addTri(bot, ring[i], ring[next])
        }
        return finalizeMesh(pos, norm, idx)
    }

    private fun buildPyramidGeometry(): MeshData {
        val apex = floatArrayOf(0f, 0.85f, 0f)
        val c0 = floatArrayOf(-0.75f, -0.6f, 0.75f)
        val c1 = floatArrayOf(0.75f, -0.6f, 0.75f)
        val c2 = floatArrayOf(0.75f, -0.6f, -0.75f)
        val c3 = floatArrayOf(-0.75f, -0.6f, -0.75f)
        val pos = ArrayList<Float>()
        val norm = ArrayList<Float>()
        val idx = ArrayList<Short>()
        fun addTri(a: FloatArray, b: FloatArray, c: FloatArray) {
            val ux = b[0] - a[0]; val uy = b[1] - a[1]; val uz = b[2] - a[2]
            val vx = c[0] - a[0]; val vy = c[1] - a[1]; val vz = c[2] - a[2]
            var nx = uy * vz - uz * vy
            var ny = uz * vx - ux * vz
            var nz = ux * vy - uy * vx
            val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-5f)
            nx /= len; ny /= len; nz /= len
            val base = pos.size / 3
            for (p in arrayOf(a, b, c)) {
                pos.add(p[0]); pos.add(p[1]); pos.add(p[2])
                norm.add(nx); norm.add(ny); norm.add(nz)
            }
            idx.add(base.toShort()); idx.add((base + 1).toShort()); idx.add((base + 2).toShort())
        }
        addTri(apex, c0, c1)
        addTri(apex, c1, c2)
        addTri(apex, c2, c3)
        addTri(apex, c3, c0)
        addTri(c0, c2, c1)
        addTri(c0, c3, c2)
        return finalizeMesh(pos, norm, idx)
    }

    private fun buildTorusGeometry(rMajor: Float, rMinor: Float, segU: Int, segV: Int): MeshData {
        val pos = ArrayList<Float>()
        val norm = ArrayList<Float>()
        val idx = ArrayList<Short>()
        for (j in 0..segV) {
            val v = j.toDouble() / segV * PI * 2.0
            val cv = cos(v).toFloat(); val sv = sin(v).toFloat()
            for (i in 0..segU) {
                val u = i.toDouble() / segU * PI * 2.0
                val cu = cos(u).toFloat(); val su = sin(u).toFloat()
                pos.add((rMajor + rMinor * cv) * cu)
                pos.add((rMajor + rMinor * cv) * su)
                pos.add(rMinor * sv)
                norm.add(cv * cu); norm.add(cv * su); norm.add(sv)
            }
        }
        for (j in 0 until segV) {
            for (i in 0 until segU) {
                val a = j * (segU + 1) + i
                val b = (j + 1) * (segU + 1) + i
                val c = b + 1
                val d = a + 1
                idx.add(a.toShort()); idx.add(b.toShort()); idx.add(d.toShort())
                idx.add(b.toShort()); idx.add(c.toShort()); idx.add(d.toShort())
            }
        }
        return finalizeMesh(pos, norm, idx)
    }

    private fun buildSphereGeometry(rad: Float, segW: Int, segH: Int): MeshData {
        val pos = ArrayList<Float>()
        val norm = ArrayList<Float>()
        val idx = ArrayList<Short>()
        for (y in 0..segH) {
            val phi = y.toDouble() / segH * PI
            for (x in 0..segW) {
                val theta = x.toDouble() / segW * PI * 2.0
                val nx = (-cos(theta) * sin(phi)).toFloat()
                val ny = cos(phi).toFloat()
                val nz = (sin(theta) * sin(phi)).toFloat()
                pos.add(rad * nx); pos.add(rad * ny); pos.add(rad * nz)
                norm.add(nx); norm.add(ny); norm.add(nz)
            }
        }
        for (y in 0 until segH) {
            for (x in 0 until segW) {
                val a = y * (segW + 1) + x
                val b = a + segW + 1
                idx.add(a.toShort()); idx.add(b.toShort()); idx.add((a + 1).toShort())
                idx.add(b.toShort()); idx.add((b + 1).toShort()); idx.add((a + 1).toShort())
            }
        }
        return finalizeMesh(pos, norm, idx)
    }

    private fun finalizeMesh(pos: List<Float>, norm: List<Float>, idx: List<Short>): MeshData {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var minZ = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in pos.indices step 3) {
            val x = pos[i]; val y = pos[i + 1]; val z = pos[i + 2]
            if (x < minX) minX = x; if (y < minY) minY = y; if (z < minZ) minZ = z
            if (x > maxX) maxX = x; if (y > maxY) maxY = y; if (z > maxZ) maxZ = z
        }
        return MeshData(
            positions = pos.toFloatArray(),
            normals = norm.toFloatArray(),
            indices = idx.toShortArray(),
            minPos = floatArrayOf(minX, minY, minZ),
            maxPos = floatArrayOf(maxX, maxY, maxZ),
        )
    }
}
