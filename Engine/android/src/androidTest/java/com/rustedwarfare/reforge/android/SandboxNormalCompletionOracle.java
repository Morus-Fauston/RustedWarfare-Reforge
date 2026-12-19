package com.rustedwarfare.reforge.android;

import com.badlogic.gdx.utils.JsonValue;

/** TEST-only one-Move lifecycle for fixed sandbox goals with open normal-clear areas.
 * Caller validates ordered actual step/action/world identity and fixed content qualification. */
public final class SandboxNormalCompletionOracle {
    private final double targetX,targetY;
    private double x,y,speed,heading,steering,nearTime;
    private boolean normal,failed,queued;
    private static void require(boolean value,String message){if(!value)throw new IllegalArgumentException("Normal completion: "+message);}
    private static double number(JsonValue value,String key){
        require(value!=null&&value.has(key)&&value.get(key).isNumber()&&Double.isFinite(value.getDouble(key)),"invalid "+key);
        return value.getDouble(key);
    }
    // The command receipt carries a task. The path is published by a later simulation step.
    static JsonValue queuedTarget(JsonValue unit, double x, double y) {
        JsonValue tasks=unit.get("tasks");
        require(tasks!=null && tasks.isArray() && tasks.size==1 && "move".equals(tasks.get(0).getString("kind","")),
            "missing or replaced Move task");
        JsonValue target=tasks.get(0).get("target");
        require(number(target,"x")==x && number(target,"y")==y, "queued Move target differs from command");
        require(unit.get("moveTarget").isNull() && unit.get("pathPoints").isArray() && unit.get("pathPoints").size==0
            && number(unit,"speed")==0, "queued Move already active");
        return target;
    }
    private boolean goal(JsonValue value){
        JsonValue goal=value.get("moveTarget");
        return goal!=null&&goal.isObject()&&number(goal,"x")==targetX&&number(goal,"y")==targetY;
    }
    private void remember(JsonValue unit){
        x=number(unit.get("position"),"x");y=number(unit.get("position"),"y");speed=number(unit,"speed");
        heading=number(unit,"heading");steering=number(unit,"angularVelocity");
        require(speed>=0&&speed<=1.1,"invalid speed");
    }
    public SandboxNormalCompletionOracle(JsonValue target,JsonValue afterMove){
        targetX=number(target,"x");targetY=number(target,"y");
        queued=afterMove.get("moveTarget").isNull();
        if(queued) queuedTarget(afterMove,targetX,targetY);
        else require(goal(afterMove)&&afterMove.get("pathPoints")!=null&&afterMove.get("pathPoints").isArray()&&afterMove.get("pathPoints").size>0,"new Move not active");
        remember(afterMove);
    }
    public void observe(JsonValue unit,JsonValue events,boolean advancing){
        try{require(!failed,"earlier failure latched");observeChecked(unit,events,advancing);}
        catch(RuntimeException failure){failed=true;throw failure;}
    }
    private void observeChecked(JsonValue unit,JsonValue events,boolean advancing){
        double nx=number(unit.get("position"),"x"),ny=number(unit.get("position"),"y"),ns=number(unit,"speed");
        double nh=number(unit,"heading"),ncg=number(unit,"angularVelocity");
        require(events!=null&&events.isArray(),"missing events");
        int arrivals=0;
        if(advancing)for(JsonValue event:events)if(event.getString("unitId","").equals("u1")){
            String kind=event.getString("kind","");
            require(!kind.equals("movement-cancelled")&&!kind.equals("path-unreachable"),"cancellation cannot replace normal completion");
            if(kind.equals("movement-arrived"))arrivals++;
        }
        require(arrivals<=1&&(!normal||arrivals==0),"duplicate normal event");
        if(queued){
            require(arrivals==0, "arrived before activation");
            if(advancing){
                require(goal(unit)&&unit.get("pathPoints").size>0, "missing active route");
                queued=false;
            } else {
                queuedTarget(unit,targetX,targetY);
                require(nx==x&&ny==y&&nh==heading&&ncg==steering, "queued motion without a tick");
                return;
            }
        }
        if(advancing&&!normal){
            double dx=x-targetX,dy=y-targetY;if(dx*dx+dy*dy<1681)nearTime+=1;
            if(arrivals==1){double radius=nearTime>340?36:nearTime>240?16:7;
                require(dx*dx+dy*dy<radius*radius,"normal event outside strict entry radius");normal=true;}
        }
        JsonValue path=unit.get("pathPoints"),target=unit.get("moveTarget");
        require(path!=null&&path.isArray()&&target!=null,"missing path/target");
        if(normal){
            require(target.isNull()&&path.size==0,"goal/path restored after normal clear");
            require(nh==heading&&ncg==0&&ns==0&&nx==x&&ny==y&&unit.getString("movementState","").equals("idle"),
                "arrival must stop immediately and remain stationary");
        }else require(goal(unit)&&path.size>0,"goal cleared/replaced without actual normal event");
        if(!advancing)require(nx==x&&ny==y&&ns==speed&&nh==heading&&ncg==steering,"motion changed without a tick");
        remember(unit);
    }
    public boolean normalCleared(){return !failed&&normal;}
    public boolean stopped(){return !failed&&normal&&speed==0;}
}
