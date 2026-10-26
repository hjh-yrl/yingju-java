-- v59i 剪辑工作台：烧录字幕开关（每集时间线可控制合成时是否把对白烧进画面）
ALTER TABLE render_timelines ADD COLUMN burn_subtitle TINYINT NOT NULL DEFAULT 1 COMMENT '合成时是否烧录对白字幕';
