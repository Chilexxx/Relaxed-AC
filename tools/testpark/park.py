"""park.py: writes the test park data pack (world/datapacks/acpark). /function ac:park = the signs; ac:build/* builds it."""
import json,os,shutil
R=os.path.join(os.path.dirname(os.path.abspath(__file__)),'..','world','datapacks','acpark'); F=os.path.join(R,'data','ac','function')
shutil.rmtree(R,ignore_errors=True); os.makedirs(F+'/build'); Y=150
json.dump({"pack":{"description":"RelaxedAC test park","min_format":88,"max_format":9999}},open(R+'/pack.mcmeta','w'))
fn={}
def out(n,ls): fn.setdefault(n,[]).extend(ls)
def sign(x,y,z,rot,lines,cmd,wood='oak'):
    L=(lines+['']*4)[:4]; m=[{"text":t,"bold":i==0} for i,t in enumerate(L)]; m[0]["click_event"]={"action":"run_command","command":cmd}
    return f'setblock {x} {y} {z} {wood}_sign[rotation={rot}]{{is_waxed:1b,front_text:{{messages:{json.dumps(m)}}},back_text:{{messages:{json.dumps(m)}}}}}'
def fill(a,b,c,d,e,f,bl): return f'fill {a} {b} {c} {d} {e} {f} {bl}'
P=[]  # name, hub text, floor block, kit, blocks(x0)->list, extra start signs
def lot(key,text,kit,body,extra=(),w=16,start=None): P.append((key,text,kit,body,extra,w,start))
h=lambda s,i:f'item replace entity @s hotbar.{s} with {i}'
def run(x):
    o=[]
    for k,z in enumerate((8,12,17,23)): o+=[fill(x,Y,z,x+16,Y,z+k,'air'),fill(x,Y-1,z,x+16,Y-1,z+k,'red_concrete')]
    for i in range(5): o+=[fill(x,Y+1+i,30+i,x+7,Y+1+i,30+i,'oak_stairs[facing=south]'),fill(x,Y+1+i,40-i,x+7,Y+1+i,40-i,'oak_stairs[facing=north]'),fill(x+9,Y+1,30+2*i,x+16,Y+1,30+2*i,'smooth_stone_slab')]
    o+=[fill(x,Y+5,35,x+7,Y+5,35,'oak_planks'),fill(x,Y+3,46,x+16,Y+3,58,'glass')]; return o
lot('run',['Run and jump','gaps, stairs,','slabs, low roof'],[],run)
GR=['ice','packed_ice','blue_ice','slime_block','honey_block','soul_sand','soul_soil','mud','hay_block']
def ground(x):
    o=[fill(x,Y,6+5*i,x+16,Y,10+5*i,b) for i,b in enumerate(GR)]
    return o+[fill(x,Y+1,53,x+5,Y+1,57,'cobweb'),fill(x+6,Y+1,53,x+10,Y+1,57,'sweet_berry_bush[age=2]'),fill(x+11,Y,53,x+16,Y,57,'powder_snow'),fill(x+11,Y-1,53,x+16,Y-1,57,'stone')]
lot('ground',['Strange ground','ice, slime, honey','soul sand, cobweb'],[h(0,'leather_boots')],ground)
def climb(x):
    o=[fill(x,Y+1,30,x+16,Y+16,31,'stone')]
    for a,b in ((1,'ladder[facing=north]'),(4,'vine[south=true]')): o+=[fill(x+a,Y+1,29,x+a+1,Y+16,29,b)]
    for y in range(1,17): o.append(fill(x+7,Y+y,29,x+7,Y+y,29,'scaffolding[distance=0]'))
    o+=[fill(x+10,Y+1,29,x+10,Y+15,29,'twisting_vines_plant'),f'setblock {x+10} {Y+16} 29 twisting_vines']
    for a,b in ((0,'slime_block'),(6,'hay_block')): o.append(fill(x+a,Y,32,x+a+4,Y,40,b))
    return o+[fill(x+12,Y-2,32,x+16,Y,40,'stone'),fill(x+13,Y-1,33,x+15,Y,39,'water')]
lot('climb',['Climb and fall','ladder, vines,','slime, hay, water'],[],climb)
def water(x): return [fill(x,Y-7,8,x+16,Y,56,'stone'),fill(x+1,Y-6,9,x+15,Y,55,'water'),fill(x+3,Y-7,20,x+4,Y-7,21,'soul_sand'),fill(x+11,Y-7,20,x+12,Y-7,21,'magma_block'),fill(x+1,Y+1,30,x+15,Y+1,36,'glass'),fill(x+1,Y,30,x+15,Y,36,'glass')]
lot('water',['Water','swim, bubbles,','under the glass'],[h(0,'trident[enchantments={riptide:3}]')],water)
def bridge(x): return [fill(x,Y,9,x+16,Y,54,'air'),fill(x,Y-12,8,x+16,Y-8,55,'glass hollow'),fill(x,Y-8,9,x+16,Y-8,54,'air'),fill(x+1,Y-11,9,x+15,Y-10,54,'water')]+[fill(x+8,Y-11,8,x+8,Y,8,'stone'),fill(x+8,Y-11,9,x+8,Y,9,'ladder[facing=south]')]
lot('bridge',['Bridging','over a gap of 46','fall = water'],[h(i,'white_wool 64') for i in range(6)]+[h(8,'shears')],bridge)
def arena(x): return []
Z='{{NoAI:{},Silent:1b,PersistenceRequired:1b,Tags:["acmob"],equipment:{{head:{{id:"stone_button",count:1}}}}}}'
lot('fight',['Fighting','hit zombies','normally'],[h(0,'iron_sword'),h(1,'iron_axe'),h(2,'bow'),h(3,'arrow 64'),h(4,'shield'),h(5,'mace'),h(6,'cooked_beef 32')],arena,[(['1 zombie','stands still'],'function ac:mob1'),(['5 zombies','that walk'],'function ac:mob5'),(['Remove','all zombies'],'function ac:nomobs')])
MB=['stone','deepslate','dirt','sand','oak_log','coal_ore','iron_ore','obsidian','netherrack','oak_leaves']
def mine(x): return [fill(x+1,Y+1,10+4*i,x+15,Y+3,11+4*i,b+('[persistent=true]' if 'leaves' in b else '')) for i,b in enumerate(MB)]
lot('mine',['Mining','10 kinds of','blocks'],[h(0,'diamond_pickaxe'),h(1,'diamond_pickaxe[enchantments={efficiency:5}]'),h(2,'diamond_shovel'),h(3,'diamond_axe'),h(4,'iron_pickaxe'),h(5,'shears')],mine,[(['Fill again','all blocks back'],'function ac:mine_again'),(['Haste 2','for 60 s'],'effect give @s haste 60 1')])
def ride(x):
    o=[fill(x,Y-1,8,x+6,Y,56,'stone'),fill(x+1,Y,9,x+5,Y,55,'water'),fill(x+9,Y,8,x+9,Y,56,'redstone_block'),fill(x+9,Y+1,8,x+9,Y+1,56,'powered_rail[shape=north_south,powered=true]')]
    return o+[fill(x+9,Y+1,57,x+9,Y+1,57,'stone'),fill(x+9,Y+1,7,x+9,Y+1,7,'stone')]
lot('ride',['Riding','boat, minecart,','horse, pig, camel'],[h(0,'oak_boat'),h(1,'minecart'),h(2,'carrot_on_a_stick')],ride,[(['Animals','horse, pig, camel'],'function ac:animals')])
lot('air',['In the air','elytra, pearls,','wind charges'],['item replace entity @s armor.chest with elytra[unbreakable={}]',h(0,'firework_rocket 64'),h(1,'ender_pearl 16'),h(2,'wind_charge 64'),h(3,'chorus_fruit 16'),h(4,'trident[enchantments={riptide:3}]')],lambda x:[fill(x+4,Y+60,4,x+12,Y+60,12,'glass')],[(['Up high','for the elytra'],'function ac:high')])
E=[('Speed 2','speed 60 1'),('Jump 3','jump_boost 60 2'),('Float up','levitation 5 1'),('Slow fall','slow_falling 60 0'),('Slowness 2','slowness 60 1')]
lot('potion',['Potions','speed, jump,','floating'],[],lambda x:[fill(x+i,Y+1,20+6*i,x+16-i,Y+1,20+6*i,'stone') for i in range(5)],[([n,'60 seconds' if '60' in c else '5 seconds'],'effect give @s '+c) for n,c in E]+[(['No potions'],'effect clear @s')])
def misc(x):
    o=[f'setblock {x+3} {Y+1} 14 red_bed[facing=south,part=foot]',f'setblock {x+3} {Y+1} 15 red_bed[facing=south,part=head]']
    for i in range(5): o+=[f'setblock {x+8} {Y+1} {14+3*i} sticky_piston[facing=east]',f'setblock {x+9} {Y+1} {14+3*i} slime_block',f'setblock {x+7} {Y+1} {14+3*i} stone',f'setblock {x+7} {Y+2} {14+3*i} stone_button[face=floor]']
    o+=[f'setblock {x+3} {Y+1} 24 shulker_box',f'setblock {x+3} {Y+1} 28 oak_fence_gate',fill(x,Y+1,29,x+6,Y+1,29,'oak_fence'),f'setblock {x+3} {Y+1} 29 oak_door[half=lower]',f'setblock {x+3} {Y+2} 29 oak_door[half=upper]',f'setblock {x+13} {Y+1} 24 chest',f'setblock {x+13} {Y+1} 26 crafting_table']
    return o+[fill(x+6,Y+1,44,x+10,Y+5,44,'obsidian'),fill(x+7,Y+2,44,x+9,Y+4,44,'nether_portal[axis=x]')]
lot('misc',['Other things','bed, pistons,','portal, doors'],[h(0,'cooked_beef 16')],misc,[(['Night','so you can sleep'],'time set midnight'),(['Kill me','tests respawning'],'function ac:die'),(['Day'],'time set noon')])
def farm(x): return [c for i in range(4) for c in (fill(x+1+4*i,Y,10,x+3+4*i,Y,50,'farmland[moisture=7]'),fill(x+2+4*i,Y,10,x+2+4*i,Y,50,'water'),fill(x+1+4*i,Y+1,10,x+1+4*i,Y+1,50,'wheat[age=7]'),fill(x+3+4*i,Y+1,10,x+3+4*i,Y+1,50,'wheat[age=7]'))]
lot('farm',['Farm','walk the same rows','(macro test)'],[h(0,'diamond_hoe'),h(1,'wheat_seeds 64'),h(2,'wheat_seeds 64')],farm,[(['Grow again'],'function ac:farm_again')])
HK=['walk','jump','speed','fly','timer','reach','aura']
lot('hacker',['Hacked player','switch hacks of','BedrockHack on'],[h(0,'iron_sword')],lambda x:[],[(['Bring the bot'],'function ac:bot')]+[([k.capitalize()+' on'],f'say bot {k} on') for k in HK]+[(['ALL OFF'],'say bot off')],w=40)
x=4000; X={}; spot=[]
for key,text,kit,body,extra,w,_ in P:
    X[key]=x; b='build/'+key
    out(b,[fill(x-1,Y-13,a,x+w+1,Y+20,min(a+12,66),'air') for a in range(-1,66,13)]+[fill(x-1,Y-1,-1,x+w+1,Y-1,66,'stone'),fill(x-1,Y,-1,x+w+1,Y,66,'smooth_stone'),fill(x-1,Y+1,-1,x-1,Y+4,66,'glass'),fill(x+w+1,Y+1,-1,x+w+1,Y+4,66,'glass'),fill(x-1,Y+1,-1,x+w+1,Y+4,-1,'glass'),fill(x-1,Y+1,66,x+w+1,Y+4,66,'glass')])
    out(b,[fill(x+a,Y,z,x+a,Y,z,'sea_lantern') for a in (2,w-2) for z in (3,63)]); out(b,body(x))
    S=[(['Back','to the start'],'function ac:park')]+[(['New items'],f'function ac:{key}')]+list(extra)
    out(b,[sign(x+1+2*i if len(S)<=8 else x+1+2*i,Y+1,0,0,t,c,'birch' if i==0 else 'oak') for i,(t,c) in enumerate(S)]+[sign(x+w//2,Y+1,64,8,['Back','to the start'],'function ac:park','birch')])
    out(key,['gamemode survival @s','clear @s','effect clear @s']+kit+['effect give @s instant_health 1 4 true','effect give @s saturation 2 10 true',f'tp @s {x+w//2}.5 {Y+1} 3.5 0 0']); x+=w+8
# the start: a round of signs
hx,hz=3960,0; out('build/park',[fill(hx-10,Y,hz-10,hx+10,Y+6,hz+10,'air'),fill(hx-10,Y,hz-10,hx+10,Y,hz+10,'polished_andesite'),fill(hx-10,Y+1,hz-10,hx+10,Y+3,hz-10,'glass'),fill(hx-10,Y+1,hz+10,hx+10,Y+3,hz+10,'glass'),fill(hx-10,Y+1,hz-10,hx-10,Y+3,hz+10,'glass'),fill(hx+10,Y+1,hz-10,hx+10,Y+3,hz+10,'glass')]+[f'setblock {hx+a} {Y} {hz+c} sea_lantern' for a in (-6,0,6) for c in (-6,0,6)])
for i,(key,text,*_) in enumerate(P):
    a=hx-6+2*(i%7); z=hz+(5 if i<7 else 8); y=Y+1+(0 if i<7 else 1)
    if i>=7: out('build/park',[f'setblock {a} {Y+1} {z} polished_andesite'])
    out('build/park',[sign(a,y,z,8,text,f'function ac:{key}','cherry' if key=='hacker' else 'oak')])
out('build/park',[sign(hx-4,Y+1,hz-5,0,['Survival'],'gamemode survival @s'),sign(hx-2,Y+1,hz-5,0,['Creative'],'gamemode creative @s'),sign(hx,Y+1,hz-5,0,['Anticheat','settings'],'rac settings'),sign(hx+2,Y+1,hz-5,0,['Flags','history'],'rac history'),sign(hx+4,Y+1,hz-5,0,['Day'],'time set noon')])
for i,(t,c) in enumerate([(['Lag','15 TPS'],'15'),(['Lag','10 TPS'],'10'),(['Lag','5 TPS'],'5'),(['Lag','freezes of','1.5 seconds'],'freeze'),(['Lag','random','hiccups'],'random'),(['Lag OFF'],'off')]):
    a=hx-5+2*i; out('build/park',[f'setblock {a} {Y+1} {hz-8} polished_andesite',sign(a,Y+2,hz-8,0,t,'lag '+c,'cherry')])
out('park',['effect clear @s',f'tp @s {hx}.5 {Y+1} {hz}.5 0 0','title @s actionbar {"text":"Click a sign to go to a course","color":"aqua"}'])
fx=X['fight']; out('mob1',[f'summon zombie {fx+8} {Y+1} 14 '+Z.format('1b')]); out('mob5',[f'summon zombie {fx+3+2*i} {Y+1} 24 '+Z.format('0b') for i in range(5)])
out('nomobs',['kill @e[tag=acmob]','title @s actionbar {"text":"Zombies removed","color":"aqua"}']); out('mine_again',mine(X['mine'])); out('farm_again',[c for c in farm(X['farm']) if 'wheat' in c])
rx=X['ride']; out('animals',['kill @e[tag=acride]',f'summon horse {rx+13} {Y+1} 10 {{Tame:1b,Tags:["acride"],equipment:{{saddle:{{id:"saddle",count:1}}}}}}',f'summon pig {rx+13} {Y+1} 14 {{Tags:["acride"],equipment:{{saddle:{{id:"saddle",count:1}}}}}}',f'summon camel {rx+13} {Y+1} 18 {{Tags:["acride"],equipment:{{saddle:{{id:"saddle",count:1}}}}}}'])
ax=X['air']; out('high',[f'tp @s {ax+8}.5 {Y+61} 8.5 0 0']); mx=X['misc']; out('die',[f'spawnpoint @s {mx+8} {Y+1} 4','kill @s'])
bx=X['hacker']; out('bot',[f'tp BedrockHack {bx+26} {Y+1} 24 0 0','gamemode survival BedrockHack','say bot off'])
out('build/all',['function ac:build/park']+[f'function ac:build/{p[0]}' for p in P])
# signs (and the blocks under them) come back within 2 s when somebody breaks them
for ls in [l for n,l in list(fn.items()) if n.startswith('build/')]:
    for l in ls:
        if '_sign[' in l:
            _,a,b,c,d=l.split(' ',4); out('signs',[f'execute if loaded {a} {b} {c} if block {a} {int(b)-1} {c} air run setblock {a} {int(b)-1} {c} smooth_stone',f'execute if loaded {a} {b} {c} unless block {a} {b} {c} {d.split("[")[0]} run {l}'])
out('signs',['schedule function ac:signs 2s'])
os.makedirs(R+'/data/minecraft/tags/function'); json.dump({"values":["ac:signs"]},open(R+'/data/minecraft/tags/function/load.json','w'))
out('fight',['kill @e[tag=acmob]','function ac:mob1','function ac:mob5'])
for n,ls in fn.items(): open(f'{F}/{n}.mcfunction','w',encoding='utf-8',newline='\n').write('\n'.join(ls)+'\n')
print(x,' '.join(p[0] for p in P)); print('forceload add',3940,-16,x,80)
