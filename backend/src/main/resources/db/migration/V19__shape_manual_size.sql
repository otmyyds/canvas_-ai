-- 逻辑图 fork 节点允许用户在文字贴合范围内手动调整尺寸
alter table shapes add column manual_size boolean not null default false;
