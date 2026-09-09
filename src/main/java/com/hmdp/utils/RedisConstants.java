package com.hmdp.utils;

public class RedisConstants {
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;
    /** JWT 登录设备在线表，ZSet：member=deviceId，score=最后活跃时间戳 */
    public static final String LOGIN_DEVICE_KEY = "login:device:";
    public static final Long LOGIN_DEVICE_TTL = 7 * 24 * 3600L;
    /** JWT 黑名单：member=jti */
    public static final String LOGIN_BLACKLIST_KEY = "login:blacklist:";

    public static final Long CACHE_NULL_TTL = 2L;

    public static final Long CACHE_SHOP_TTL = 30L;
    public static final String CACHE_SHOP_KEY = "cache:shop:";

    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL = 10L;

    /** 秒杀库存 key */
    public static final String SECKILL_STOCK_KEY = "seckill:stock:";
    /** 秒杀一人一单去重 set */
    public static final String SECKILL_USER_KEY = "seckill:user:";
    /** 秒杀令牌桶限流 key（按 IP） */
    public static final String SECKILL_RATE_LIMIT_KEY = "seckill:rate:";

    /** 店铺热度 ZSet：member=shopId，score=热度分 */
    public static final String SHOP_HEAT_KEY = "shop:heat:";
    /** 店铺 Geo 空间索引 */
    public static final String SHOP_GEO_KEY = "shop:geo:";

    /** 博客点赞用户集合 */
    public static final String BLOG_LIKED_KEY = "blog:liked:";
    /** 博客点赞计数器 */
    public static final String BLOG_LIKED_COUNT_KEY = "blog:liked:count:";
    /** 博客收藏用户集合 */
    public static final String BLOG_FAVORITE_KEY = "blog:favorite:";

    /** 店铺浏览 UV（HyperLogLog） */
    public static final String PAGE_UV_KEY = "stats:uv:";
    /** 每日活跃 DAU（Bitmap） */
    public static final String PAGE_DAU_KEY = "stats:dau:";

    public static final String FEED_KEY = "feed:";
    public static final String USER_SIGN_KEY = "sign:";

    public static final Long CACHE_SHOP_TYPE_TTL = 30L;
    public static final String CACHE_SHOP_TYPE_KEY = "cache:shop:type:";
    public static final Long DEFAULT_NULL_TTL = 2L;
}
