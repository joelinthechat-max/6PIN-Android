import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
};
const allowedCountries = new Set(["ng", "us", "uk", "cn", "au"]);
const allowedCategories = new Set(["breaking", "education", "entertainment", "crime", "technology"]);
const apiCountry: Record<string,string> = { ng:"ng", us:"us", uk:"gb", cn:"cn", au:"au" };
const json = (body: unknown, status=200) =>
  new Response(JSON.stringify(body), { status, headers: { ...cors, "content-type":"application/json", "cache-control":"no-store" } });

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "GET") return json({ error:"Method not allowed" },405);

  try {
    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const anonKey = Deno.env.get("SUPABASE_ANON_KEY");
    const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    const newsKey = Deno.env.get("NEWSDATA_API_KEY");
    if (!supabaseUrl || !anonKey || !serviceKey) return json({ error:"Backend is not configured" },503);
    if (!newsKey) return json({ error:"News provider key has not been configured" },503);

    const authHeader = req.headers.get("Authorization") ?? "";
    const userClient = createClient(supabaseUrl, anonKey, { global:{ headers:{ Authorization:authHeader } } });
    const { data:{ user }, error:authError } = await userClient.auth.getUser();
    if (authError || !user) return json({ error:"Unauthorized" },401);

    const url = new URL(req.url);
    const country = (url.searchParams.get("country") ?? "ng").toLowerCase();
    const category = (url.searchParams.get("category") ?? "breaking").toLowerCase();
    const pageToken = url.searchParams.get("page");
    if (!allowedCountries.has(country)) return json({ error:"Unsupported country" },400);
    if (!allowedCategories.has(category)) return json({ error:"Unsupported category" },400);
    if (pageToken && pageToken.length > 2000) return json({ error:"Invalid page token" },400);

    const admin = createClient(supabaseUrl, serviceKey, { auth:{ persistSession:false, autoRefreshToken:false } });
    const { data:categoryRow } = await admin.from("news_categories").select("id").eq("slug",category).maybeSingle();

    const freshAfter = new Date(Date.now() - 10 * 60 * 1000).toISOString();
    const cacheQuery = admin.from("news_articles")
      .select("id,provider_id,title,description,image_url,article_url,source_name,country_code,language_code,published_at,is_breaking,category_id")
      .eq("country_code",country).eq("is_published",true)
      .gte("fetched_at",freshAfter).order("published_at",{ascending:false}).limit(30);
    const { data:cached, error:cacheError } = categoryRow?.id
      ? await cacheQuery.eq("category_id",categoryRow.id)
      : await cacheQuery;
    if (!cacheError && cached && cached.length > 0 && !pageToken) {
      return json({ articles:cached, cached:true, country, category });
    }

    const providerUrl = new URL("https://newsdata.io/api/1/latest");
    providerUrl.searchParams.set("apikey",newsKey);
    providerUrl.searchParams.set("country",apiCountry[country]);
    if (category !== "breaking") providerUrl.searchParams.set("category",category);
    providerUrl.searchParams.set("language","en");
    if (pageToken) providerUrl.searchParams.set("page",pageToken);
    const response = await fetch(providerUrl.toString(), { headers:{ "accept":"application/json" } });
    if (!response.ok) {
      console.error("News provider returned",response.status);
      if (cached?.length) return json({ articles:cached, cached:true, stale:true, country, category });
      return json({ error:"News provider is temporarily unavailable" },502);
    }
    const payload = await response.json();
    if (!Array.isArray(payload.results)) return json({ error:"Invalid news provider response" },502);

    const rows = payload.results
      .filter((item:any) => typeof item.article_id === "string" && typeof item.title === "string" && typeof item.link === "string")
      .map((item:any) => ({
        provider_id:item.article_id,
        title:item.title.slice(0,500),
        description:typeof item.description === "string" ? item.description.slice(0,3000) : null,
        image_url:typeof item.image_url === "string" ? item.image_url : null,
        article_url:item.link,
        source_name:typeof item.source_name === "string" ? item.source_name.slice(0,160) : null,
        country_code:country,
        language_code:Array.isArray(item.language) ? item.language[0] : (item.language ?? "en"),
        category_id:categoryRow?.id ?? null,
        published_at:item.pubDate ? new Date(item.pubDate).toISOString() : null,
        fetched_at:new Date().toISOString(),
        is_breaking:false,
        is_published:true,
      }));
    if (rows.length) {
      const { error:upsertError } = await admin.from("news_articles").upsert(rows,{ onConflict:"provider_id" });
      if (upsertError) {
        console.error("News cache write failed",upsertError.message);
        return json({ error:"Could not save news cache" },500);
      }
    }
    const providerIds = rows.map((row:any) => row.provider_id);
    const { data: savedRows, error: savedRowsError } = providerIds.length
      ? await admin.from("news_articles")
          .select("id,provider_id,title,description,image_url,article_url,source_name,country_code,language_code,published_at,is_breaking,category_id")
          .in("provider_id", providerIds)
          .order("published_at", { ascending:false })
          .limit(30)
      : { data:[], error:null };
    if (savedRowsError) {
      console.error("News cache read failed", savedRowsError.message);
      return json({ error:"Could not load saved news articles" },500);
    }
    return json({ articles:savedRows ?? [], cached:false, country, category, nextPage:payload.nextPage ?? null });
  } catch (error) {
    console.error("news-feed failed",error);
    return json({ error:"News request failed" },500);
  }
});