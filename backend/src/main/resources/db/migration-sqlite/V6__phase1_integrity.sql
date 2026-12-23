-- 轻量版补齐乐观锁版本列与令牌版本
alter table boards add column version integer not null default 0;
alter table users add column token_version integer not null default 0;

-- 重建 board_canvas_elements，为 asset_id 增加外键（SQLite 不支持直接 ADD CONSTRAINT）
create table board_canvas_elements_new
(
    id           char(36)     primary key,
    board_id     char(36)     not null references boards (id) on delete cascade,
    element_id   varchar(255) not null,
    element_type varchar(64)  not null,
    record_json  text         not null,
    x            real,
    y            real,
    width        real,
    height       real,
    asset_id     char(36)     references assets (id) on delete set null,
    version      integer      not null default 1,
    created_at   timestamp    not null,
    updated_at   timestamp    not null,
    unique (board_id, element_id)
);

insert into board_canvas_elements_new
    (id, board_id, element_id, element_type, record_json, x, y, width, height, asset_id, version, created_at, updated_at)
select id,
       board_id,
       element_id,
       element_type,
       record_json,
       x,
       y,
       width,
       height,
       case
           when asset_id is not null and exists (select 1 from assets a where a.id = board_canvas_elements.asset_id)
               then asset_id
           else null
       end,
       version,
       created_at,
       updated_at
  from board_canvas_elements;

drop table board_canvas_elements;
alter table board_canvas_elements_new rename to board_canvas_elements;

create index if not exists idx_canvas_elements_board on board_canvas_elements (board_id, x, y);
create index if not exists idx_canvas_elements_asset on board_canvas_elements (asset_id);
