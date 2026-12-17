-- 逻辑图 fork 节点允许用户在文字贴合范围内手动调整尺寸
alter table shapes add column manual_size integer not null default 0;
