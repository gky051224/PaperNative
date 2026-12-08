package org.papernative.document
import org.papernative.model.*
import java.io.*
object StrokeCodec {
    private const val V1=0x504E5331
    private const val V2=0x504E5332
    fun encode(stroke: Stroke): ByteArray=ByteArrayOutputStream().use {bytes->
        DataOutputStream(bytes).use {out->
            out.writeInt(V2);out.writeUTF(stroke.id);out.writeUTF(stroke.tool.name)
            out.writeInt(stroke.color);out.writeFloat(stroke.width);out.writeLong(stroke.paintOrder)
            out.writeUTF(stroke.groupId);out.writeInt(stroke.segmentIndex);out.writeInt(stroke.points.size)
            stroke.points.forEach {p->out.writeFloat(p.x);out.writeFloat(p.y);out.writeFloat(p.pressure);out.writeLong(p.timeMillis);out.writeFloat(p.tilt);out.writeFloat(p.orientation)}
        };bytes.toByteArray()
    }
    fun decode(bytes: ByteArray): Stroke {
        require(bytes.size<=3_000_000)
        return DataInputStream(ByteArrayInputStream(bytes)).use {input->
            val version=input.readInt();require(version==V1 || version==V2)
            val id=input.readUTF();val tool=Tool.valueOf(input.readUTF())
            val color=input.readInt();val width=input.readFloat();val order=input.readLong()
            val group=if(version==V2) input.readUTF() else id
            val segment=if(version==V2) input.readInt() else 0
            val count=input.readInt();require(count in 1..MAX_POINTS)
            val points=List(count) {InkPoint(input.readFloat(),input.readFloat(),input.readFloat(),input.readLong(),input.readFloat(),input.readFloat())}
            require(input.read()==-1)
            Stroke(id,tool,color,width,points,order,group,segment)
        }
    }
}
fun normalizeStroke(stroke: Stroke): List<Stroke> {
    if(stroke.points.size<=16_000) return listOf(stroke)
    val parts=mutableListOf<Stroke>();var start=0
    while(start<stroke.points.size) {
        val end=(start+16_000).coerceAtMost(stroke.points.size)
        parts+=stroke.copy(id=newId(),points=stroke.points.subList(start,end).toList(),segmentIndex=stroke.segmentIndex+parts.size)
        if(end==stroke.points.size) break
        start=end-1
    }
    return parts
}
