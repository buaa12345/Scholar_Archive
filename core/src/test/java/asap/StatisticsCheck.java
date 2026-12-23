package asap;

import java.nio.file.Path;
import java.util.List;
import static asap.Json.*;

public final class StatisticsCheck {
    private static void expect(boolean result,String message){
        if(!result)throw new AssertionError(message);
    }

    private static D input(int year,String title){
        var a=d("scholarId","S-ONE","name","First Researcher");
        var b=d("scholarId","S-TWO","name","Second Researcher");
        return d("type","PAPER","title",title,"year",year,"fields",List.of("F-TEST"),"institutions",List.of("I-TEST"),
            "authors",List.of(a,b,b),"paper",d("publicationYear",year,"keywords",List.of("Spectral Mapping"," spectral mapping ")),
            "source",d("name","Synthetic taxonomy sample"),"isSimulated",true);
    }

    public static void main(String[] args){
        Store store=new Store.Filesystem(Path.of(args[0],"statistics-fixture"));
        var records=new Records(store,null);
        var stats=new Discovery(store,records,new Index.Local(store)).analytics;
        D initialField=d("fieldId","F-TEST","name","Original taxonomy","version",1);
        store.save("fields","F-TEST",initialField);
        store.save("institutions","I-TEST",d("institutionId","I-TEST","name","Original affiliation"));
        store.save("scholars","S-ONE",d("scholarId","S-ONE","name","First Researcher","institutionIds",List.of("I-TEST")));
        store.save("scholars","S-TWO",d("scholarId","S-TWO","name","Second Researcher"));
        records.initializeClassification();
        D old=records.publishGoverned(input(2020,"Spectral mapping archive"),null,"synthetic").record();
        stats.warm();
        D initial=stats.report("getStatsDashboard",d());
        expect(initial.n("achievementCount")==1&&initial.o("fields").n("page")==1,"Default dashboard must use page 1.");
        String version=initial.s("dataVersion");
        expect(new Discovery(store,records,new Index.Local(store)).analytics.report("getStatsDashboard",d()).equals(store.find("statsSnapshot","dashboard")),
            "A restarted renderer must use the complete persisted version.");

        store.save("portals","P-TEST",d("portalId","P-TEST","scholarId","S-ONE","hiddenAchievements",List.of(old.s("achievementId"))));
        expect(stats.report("getStatsDashboard",d()).s("dataVersion").equals(version),"Portal display changes must not affect the statistics scope.");
        expect(stats.report("getCoauthorNetwork",d("scholarId","S-ONE")).rows("edges").get(0).n("weight")==1,"Repeated authors count once per pair and record.");

        store.save("fields","F-TEST",initialField.with("name","Updated taxonomy","version",2));
        D updated=records.publishGoverned(input(2021,"Spectral mapping new edition"),null,"synthetic").record();
        D change=stats.report("getHotTopics",d("yearFrom",2021,"yearTo",2021));
        expect(change.s("comparison").equals("CLASSIFICATION_CHANGED"),"Taxonomy changes invalidate growth.");
        D trend=change.rows("fields").get(0);
        expect(trend.n("previousCount")==1&&trend.n("currentCount")==1&&trend.get("growthPercent")==null,"Keep both counts on a taxonomy change.");
        expect(change.rows("keywords").get(0).n("count")==1,"Duplicate normalized keywords count once.");

        store.save("achievements",updated.s("achievementId"),updated.with("visibility","PRIVATE"));
        expect(stats.report("getStatsDashboard",d()).n("achievementCount")==1,"Private records must leave the public dashboard.");
        expect(stats.related(old.s("achievementId"),5).rows("items").isEmpty(),"Related results must exclude private records.");
        expect(stats.report("getCoauthorNetwork",d("fieldId","F-TEST")).rows("edges").get(0).n("weight")==1,"Private records must leave edge evidence.");
        store.save("scholars","S-TWO",store.require("scholars","S-TWO").with("visibility","PRIVATE"));
        expect(stats.report("getCoauthorNetwork",d("fieldId","F-TEST")).rows("edges").isEmpty(),"Private scholars must leave the graph.");
        System.out.println("PASS persisted statistics revision, duplicate contributions, portal hiding, taxonomy drift and public visibility");
    }
}
