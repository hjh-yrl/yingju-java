-- [v133g] scenes 日/夜、内/外 枚举口径归一
-- 背景：全系统契约是 day/night + indoor/outdoor（前端 DayNight='day'|'night'、RadioPills value，
--       后端 ShotGenService/AssetService 均用 equals("day"/"night"/"indoor"/"outdoor") 判断）。
--       但 AI 生成剧本时 LLM 按提示词返回「日/夜/内/外」，历史数据里混入了中文值 →
--       表现为：剧本编辑页「日/夜」「内/外」选项不选中、幕列表徽标显示相反（日↔夜、内↔外）、
--       资产生成提示词与分镜生成提示词的环境描述失真。
-- 处理：一次性把中文值收敛为英文枚举值。幂等，可重复执行。
-- 代码侧同步加固：Mappers.normDayNight/normIndoorOutdoor（读归一）+ ScriptGenService 写归一。

UPDATE scenes SET day_night = 'night' WHERE day_night = '夜';
UPDATE scenes SET day_night = 'day'   WHERE day_night = '日';
UPDATE scenes SET indoor_outdoor = 'indoor'  WHERE indoor_outdoor = '内';
UPDATE scenes SET indoor_outdoor = 'outdoor' WHERE indoor_outdoor = '外';
