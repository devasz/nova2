package id.nova2.agent.files

import com.upokecenter.cbor.CBORObject
import java.io.File

/** PLAN-RAT R4 file manager commands. All paths are absolute paths the caller provides. */
object FileOps {

    private fun fail(err: String): CBORObject = CBORObject.NewMap().also {
        it.set("ok", CBORObject.FromObject(false))
        it.set("err", CBORObject.FromObject(err))
    }

    fun list(path: String): CBORObject {
        val f = File(path)
        if (!f.exists() || !f.isDirectory) return fail("not a directory")
        val arr = CBORObject.NewArray()
        val kids = try { f.listFiles() } catch (_: Throwable) { null } ?: emptyArray()
        for (k in kids.take(500)) {
            val m = CBORObject.NewMap()
            m.set("name", CBORObject.FromObject(k.name))
            m.set("dir", CBORObject.FromObject(k.isDirectory))
            m.set("size", CBORObject.FromObject(k.length()))
            m.set("mtime", CBORObject.FromObject(k.lastModified()))
            arr.Add(m)
        }
        return CBORObject.NewMap().also {
            it.set("ok", CBORObject.FromObject(true))
            it.set("entries", arr)
        }
    }

    fun read(path: String): CBORObject {
        val f = File(path)
        if (!f.isFile) return fail("not a file")
        if (f.length() > 2L * 1024 * 1024) return fail("too large")
        val bytes = try { f.readBytes() } catch (t: Throwable) { return fail(t.message ?: "read failed") }
        return CBORObject.NewMap().also {
            it.set("ok", CBORObject.FromObject(true))
            it.set("data", CBORObject.FromObject(bytes))
            it.set("size", CBORObject.FromObject(bytes.size))
        }
    }

    fun write(path: String, bytes: ByteArray): CBORObject {
        return try {
            val f = File(path)
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(true))
                it.set("size", CBORObject.FromObject(bytes.size))
            }
        } catch (t: Throwable) {
            fail(t.message ?: "write failed")
        }
    }

    fun delete(path: String): CBORObject {
        val f = File(path)
        if (!f.exists()) return fail("not found")
        val ok = try { f.deleteRecursively() } catch (_: Throwable) { false }
        return CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(ok)) }
    }

    fun move(from: String, to: String): CBORObject {
        val a = File(from)
        val b = File(to)
        if (!a.exists()) return fail("not found")
        b.parentFile?.mkdirs()
        val ok = try { a.renameTo(b) } catch (_: Throwable) { false }
        return CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(ok)) }
    }

    fun mkdir(path: String): CBORObject {
        val ok = try { File(path).mkdirs() } catch (_: Throwable) { false }
        return CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(ok)) }
    }
}
