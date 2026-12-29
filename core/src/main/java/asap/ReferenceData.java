package asap;

import java.util.List;
import static asap.Json.*;

/** Shared by the import adapters and the portal, independent of course fixtures. */
final class ReferenceData {
    private static final List<D> FIELDS=List.of(
        field("F02","Economics"),field("F0202","Applied Economics"),
        field("F07","Science"),field("F0701","Mathematics"),field("F0702","Physics"),
        field("F0703","Chemistry"),field("F0710","Biology"),
        field("F08","Engineering and Information Science"),field("F0809","Electronic Science and Technology"),
        field("F0810","Information and Communication Engineering"),field("F0811","Control Science and Engineering"),
        field("F0812","Computer Science and Technology"),field("F0830","Environmental Science and Engineering"),
        field("F09","Agriculture"),field("F10","Medicine"),field("F1001","Basic Medicine"),field("F-OTHER","Other"));
    private static final List<D> INSTITUTIONS=List.of(
        university("I-BUAA","Beihang University","北京航空航天大学","BUAA","Beijing University of Aeronautics and Astronautics"),
        university("I-PKU","Peking University","北京大学","PKU"),
        university("I-THU","Tsinghua University","清华大学","THU"),
        university("I-ZJU","Zhejiang University","浙江大学","ZJU"),
        university("I-SJTU","Shanghai Jiao Tong University","上海交通大学","SJTU"),
        university("I-USTC","University of Science and Technology of China","中国科学技术大学","USTC"),
        university("I-CAS","Chinese Academy of Sciences","中国科学院","CAS"));
    private static D field(String id,String name){
        return d("fieldId",id,"name",name,"parentId",id.length()==5?id.substring(0,3):null,
            "classificationCode",id.equals("F-OTHER")?null:id.substring(1));
    }
    private static D university(String id,String name,String... aliases){
        return d("institutionId",id,"name",name,"parentInstitutionId",null,"aliases",List.of(aliases));
    }
    static void install(Store store){
        store.tx(()->{
            for(D row:FIELDS)if(store.find("fields",row.s("fieldId"))==null)store.save("fields",row.s("fieldId"),row);
            for(D row:INSTITUTIONS)if(store.find("institutions",row.s("institutionId"))==null)
                store.save("institutions",row.s("institutionId"),row);
            return null;
        });
    }
}
