package dev.modreloader.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;

/** Only inert display text leaves the server. Prefer Minecraft's filtered lines when present. */
record MapSign(List<String> front, List<String> back) {
    static Map<Integer,MapSign> read(CompoundTag chunk) {
        var signs=new HashMap<Integer,MapSign>();
        var entries=chunk.getList("block_entities",Tag.TAG_COMPOUND);
        for (int i=0;i<entries.size();i++) {
            var e=entries.getCompound(i);
            if (!e.contains("front_text",Tag.TAG_COMPOUND)) continue;
            int x=e.getInt("x"),z=e.getInt("z");
            if ((x>>4)!=chunk.getInt("xPos") || (z>>4)!=chunk.getInt("zPos")) continue;
            signs.put(e.getInt("y")*256+(z&15)*16+(x&15),
                    new MapSign(lines(e.getCompound("front_text")),lines(e.getCompound("back_text"))));
        }
        return signs;
    }

    static List<String> lines(CompoundTag side) {
        var lines=side.getList(side.contains("filtered_messages",Tag.TAG_LIST)?"filtered_messages":"messages",Tag.TAG_STRING);
        var result=new ArrayList<String>(4);
        for(int i=0;i<Math.min(4,lines.size());i++) {
            var text=new StringBuilder();
            String raw=lines.getString(i);
            if(raw.length()<=8192) {
                try { plain(JsonParser.parseString(raw),text,0); }
                catch(RuntimeException malformed) { text.setLength(0); }
            }
            result.add(text.substring(0,Math.min(256,text.length())));
        }
        return List.copyOf(result);
    }

    private static void plain(JsonElement e,StringBuilder out,int depth) {
        if(e==null || depth>20 || out.length()>=256) return;
        if(e.isJsonPrimitive()) out.append(e.getAsString());
        else if(e.isJsonArray()) for(var part:e.getAsJsonArray()) plain(part,out,depth+1);
        else if(e.isJsonObject()) {
            var object=e.getAsJsonObject();
            for(String key:List.of("text","fallback","translate")) if(object.has(key)) {
                plain(object.get(key),out,depth+1); break;
            }
            plain(object.get("extra"),out,depth+1);
        }
    }
}
